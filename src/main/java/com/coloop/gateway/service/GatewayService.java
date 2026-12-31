package com.coloop.gateway.service;

import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import com.coloop.agent.event.RunEvent;
import com.coloop.agent.model.Checkpoint;
import com.coloop.agent.model.RunContext;
import com.coloop.agent.service.AgentLoop;
import com.coloop.common.AbortedException;
import com.coloop.common.ColoopHome;
import com.coloop.common.Texts;
import com.coloop.config.ColoopConfig;
import com.coloop.config.ConfigService;
import com.coloop.gateway.protocol.Connection;
import com.coloop.gateway.protocol.Protocol;
import com.coloop.gateway.protocol.ProtocolException;
import com.coloop.llm.model.ModelInfo;
import com.coloop.llm.provider.ModelRouter;
import com.coloop.llm.provider.ModelSpec;
import com.coloop.llm.provider.Provider;
import com.coloop.llm.provider.ProviderConfigException;
import com.coloop.llm.provider.ProviderFactory;
import com.coloop.security.ApprovalRequest;
import com.coloop.security.PermissionPolicy;
import com.coloop.session.model.SessionEntity;
import com.coloop.subagent.SubagentService;
import com.coloop.tool.core.AbortSignal;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

/**
 * The one authority over sessions, runs, queues, approvals and event fan-out. Transport-agnostic: a
 * {@link Connection} is anything that can receive frames.
 * <p>Queue modes for a message arriving while the session is busy:
 * <ul>
 *   <li>{@code followup} (default): run after the current run, in arrival order</li>
 *   <li>{@code steer}: injected into the current run at its next safe point</li>
 *   <li>{@code collect}: buffered; merged on {@code chat.flush} or after {@code collectWindowS} of quiet</li>
 *   <li>{@code interrupt}: abort the current run, then run this message next</li>
 * </ul>
 */
@Slf4j
public class GatewayService {
    @Getter
    public static final class ClientInfo {
        private final Connection conn;
        private final String name;
        private final String version;
        private final Set<String> subscriptions = ConcurrentHashMap.newKeySet();

        ClientInfo(Connection conn, String name, String version) {
            this.conn = conn;
            this.name = name;
            this.version = version;
        }
    }

    record Queued(String runId, String text) {
    }

    @Getter
    public static final class SessionRuntime {
        private final String key;
        private final RunContext rc;
        private final Deque<Queued> queue = new ArrayDeque<>();
        private final List<String> collect = new ArrayList<>();
        private ScheduledFuture<?> collectTimer;
        private volatile String currentRun;
        private volatile AbortSignal abort;
        private Thread worker;

        SessionRuntime(String key, RunContext rc) {
            this.key = key;
            this.rc = rc;
        }

        public synchronized String status() {
            return currentRun != null ? "running" : (queue.isEmpty() ? "idle" : "queued");
        }

        public synchronized int queued() {
            return queue.size();
        }
    }

    record Pending(String kind, String sessionKey, Map<String, Object> payload, CompletableFuture<Object> future) {
    }

    /** session id of the run executing on this thread (tool calls inherit it) — routes clarify questions */
    private static final InheritableThreadLocal<String> CURRENT_SESSION = new InheritableThreadLocal<>();

    @Getter
    private final AgentLoop loop;
    @Getter
    private final Path workspace;
    private final double collectWindowS;
    @Getter
    private final Map<String, ClientInfo> clients = new ConcurrentHashMap<>();
    @Getter
    private final Map<String, SessionRuntime> sessions = new ConcurrentHashMap<>();
    @Getter
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Map<String, Object>>> runs = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> idempotency = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong();
    private final Semaphore slots;
    private final ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());
    @Getter
    private final long startedAt = System.currentTimeMillis();
    @Getter
    private volatile boolean draining;
    /** (spec) → provider; tests replace it */
    @Setter
    private java.util.function.Function<String, Provider> providerFactory = ProviderFactory::create;
    @Setter
    private java.util.function.Function<String, List<ModelInfo>> modelLister = s -> ProviderFactory.listModels(s, 8);

    public GatewayService(AgentLoop loop, Path workspace, int maxConcurrentRuns, double collectWindowS) {
        this.loop = loop;
        this.workspace = workspace.toAbsolutePath().normalize();
        this.collectWindowS = collectWindowS;
        this.slots = new Semaphore(Math.max(1, maxConcurrentRuns));
        if (loop.getApprovals() != null) {
            loop.getApprovals().setHandler(this::approvalHandler);
        }
        loop.setClarifyHandler(this::clarifyHandler);
    }

    // ---------------------------------------------------------------- connections
    public ClientInfo attach(Connection conn, String name, String version) {
        ClientInfo info = new ClientInfo(conn, name, version);
        clients.put(conn.id(), info);
        return info;
    }

    public void announce() {
        broadcastAll("presence", presence());
    }

    public void detach(Connection conn) {
        if (clients.remove(conn.id()) != null) {
            broadcastAll("presence", presence());
        }
    }

    Map<String, Object> presence() {
        List<Map<String, Object>> list = new ArrayList<>();
        clients.values().forEach(c -> list.add(Map.of("id", c.conn.id(), "name", c.name)));
        return Map.of("clients", list);
    }

    public Map<String, Object> hello() {
        Map<String, Object> h = new LinkedHashMap<>();
        h.put("server", Protocol.SERVER);
        h.put("version", ColoopHome.VERSION);
        h.put("protocol", Protocol.VERSION);
        h.put("agents", List.of("main"));
        h.put("model", loop.getConfig().getModel().getPrimary());
        h.put("permissionMode", defaultMode());
        h.put("workspace", workspace.toString());
        h.put("queueModes", Protocol.QUEUE_MODES);
        return h;
    }

    // ---------------------------------------------------------------- event fan-out
    private void send(ClientInfo c, Map<String, Object> frame) {
        try {
            c.conn.send(frame);
        } catch (Exception e) {
            log.debug("send to {} failed: {}", c.conn.id(), e.getMessage());
        }
    }

    public void broadcast(String sessionKey, String event, Map<String, Object> payload) {
        Map<String, Object> frame = Protocol.event(event, payload, seq.incrementAndGet());
        for (ClientInfo c : List.copyOf(clients.values())) {
            if (c.subscriptions.contains(sessionKey)) {
                send(c, frame);
            }
        }
    }

    public void broadcastAll(String event, Map<String, Object> payload) {
        Map<String, Object> frame = Protocol.event(event, payload, seq.incrementAndGet());
        List.copyOf(clients.values()).forEach(c -> send(c, frame));
    }

    void sessionChanged(SessionRuntime rt) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("sessionKey", rt.key);
        p.put("status", rt.status());
        p.put("queued", rt.queued());
        synchronized (rt) {
            p.put("collecting", rt.collect.size());
        }
        broadcastAll("session", p);
    }

    // ---------------------------------------------------------------- sessions
    String defaultMode() {
        return PermissionPolicy.normalizeMode(loop.getConfig().getPermissions().getMode());
    }

    public synchronized SessionRuntime runtime(String key, boolean create) {
        if (key == null || key.isEmpty()) {
            throw new ProtocolException("bad_request", "sessionKey is required");
        }
        SessionRuntime rt = sessions.get(key);
        if (rt != null) {
            return rt;
        }
        RunContext rc = RunContext.builder().runId("").sessionId(key).workspace(workspace)
                .permissionMode(defaultMode()).build();
        if (loop.getStore() != null && loop.getStore().get(key) != null) {
            AgentLoop.restore(loop.getStore(), rc);
        } else if (!create) {
            throw new ProtocolException("not_found", "unknown session " + key);
        }
        rt = new SessionRuntime(key, rc);
        sessions.put(key, rt);
        return rt;
    }

    /** Accept a full id or an unambiguous stored prefix. */
    public String resolveKey(String key) {
        if (key == null || key.isEmpty() || sessions.containsKey(key) || loop.getStore() == null) {
            return key;
        }
        SessionEntity s = loop.getStore().find(key);
        return s != null ? s.getId() : key;
    }

    // ---------------------------------------------------------------- chat
    public Map<String, Object> chatSend(ClientInfo client, Map<String, Object> params) {
        if (draining) {
            throw new ProtocolException("draining", "gateway is shutting down");
        }
        String text = str(params.get("text")).strip();
        if (text.isEmpty()) {
            throw new ProtocolException("bad_request", "text is required");
        }
        String mode = str(params.getOrDefault("mode", "followup"));
        mode = mode.isEmpty() ? "followup" : mode;
        if (!Protocol.QUEUE_MODES.contains(mode)) {
            throw new ProtocolException("bad_request", "mode must be one of " + String.join(", ", Protocol.QUEUE_MODES));
        }
        String idem = str(params.get("idempotencyKey"));
        if (!idem.isEmpty() && idempotency.containsKey(idem)) {
            Map<String, Object> dup = new LinkedHashMap<>(idempotency.get(idem));
            dup.put("duplicate", true);
            return dup;
        }
        String key = resolveKey(str(params.get("sessionKey")));
        key = key == null || key.isEmpty() ? Texts.newId() : key;
        SessionRuntime rt = runtime(key, true);
        if (client != null) {
            client.subscriptions.add(key);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sessionKey", key);
        result.put("acceptedAt", OffsetDateTime.now(ZoneOffset.UTC).toString());
        result.put("mode", mode);
        synchronized (rt) {
            boolean busy = rt.currentRun != null;
            if ("steer".equals(mode) && busy) {
                rt.rc.getInbox().add(text);
                result.put("runId", rt.currentRun);
                result.put("steered", true);
            } else if ("collect".equals(mode)) {
                rt.collect.add(text);
                armCollect(rt);
                result.put("collected", rt.collect.size());
            } else {
                Queued item = new Queued(Texts.newId(), text);
                runs.put(item.runId(), new CompletableFuture<>());
                if ("interrupt".equals(mode)) {
                    rt.queue.addFirst(item);
                    if (busy && rt.abort != null) {
                        rt.abort.set();
                    }
                } else {
                    rt.queue.addLast(item);
                }
                result.put("runId", item.runId());
                result.put("queued", busy ? rt.queue.size() : rt.queue.size() - 1);
                ensureWorker(rt);
            }
        }
        if (!idem.isEmpty()) {
            idempotency.put(idem, result);
        }
        sessionChanged(rt);
        return result;
    }

    private void armCollect(SessionRuntime rt) {
        if (rt.collectTimer != null) {
            rt.collectTimer.cancel(false);
        }
        rt.collectTimer = timers.schedule(() -> flushCollect(rt.key), (long) (collectWindowS * 1000), TimeUnit.MILLISECONDS);
    }

    public Map<String, Object> flushCollect(String key) {
        SessionRuntime rt = runtime(key, false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sessionKey", key);
        synchronized (rt) {
            if (rt.collectTimer != null) {
                rt.collectTimer.cancel(false);
                rt.collectTimer = null;
            }
            if (rt.collect.isEmpty()) {
                out.put("runId", null);
                return out;
            }
            String text = String.join("\n\n", rt.collect);
            int merged = rt.collect.size();
            rt.collect.clear();
            Queued item = new Queued(Texts.newId(), text);
            runs.put(item.runId(), new CompletableFuture<>());
            rt.queue.addLast(item);
            ensureWorker(rt);
            out.put("runId", item.runId());
            out.put("merged", merged);
        }
        sessionChanged(rt);
        return out;
    }

    private void ensureWorker(SessionRuntime rt) {
        if (rt.worker == null || !rt.worker.isAlive()) {
            rt.worker = Thread.ofVirtual().name("session-" + Texts.truncate(rt.key, 8)).start(() -> work(rt));
        }
    }

    /** One worker per session: runs are strictly sequential within a session. */
    private void work(SessionRuntime rt) {
        while (true) {
            Queued item;
            synchronized (rt) {
                item = rt.queue.pollFirst();
                if (item == null) {
                    rt.worker = null;
                    return;
                }
            }
            try {
                slots.acquire(); // global concurrency cap across sessions
            } catch (InterruptedException e) {
                return;
            }
            try {
                execute(rt, item);
            } finally {
                slots.release();
            }
        }
    }

    private void execute(SessionRuntime rt, Queued item) {
        AbortSignal abort = new AbortSignal();
        synchronized (rt) {
            rt.currentRun = item.runId();
            rt.abort = abort;
        }
        rt.rc.setRunId(item.runId());
        if (rt.rc.getPermissionMode() == null) {
            rt.rc.setPermissionMode(defaultMode());
        }
        sessionChanged(rt);
        CURRENT_SESSION.set(rt.key);
        Map<String, Object> summary = new LinkedHashMap<>(Map.of("runId", item.runId(), "sessionKey", rt.key,
                "status", "aborted", "text", ""));
        try {
            loop.run(rt.rc, item.text(), abort, ev -> {
                var e = Protocol.agentPayload(ev, rt.key);
                broadcast(rt.key, e.getKey(), e.getValue());
                if (ev instanceof RunEvent.RunFinished f) {
                    summary.put("status", "ok");
                    summary.put("text", f.text());
                    summary.put("usage", f.usage());
                } else if (ev instanceof RunEvent.RunFailed f) {
                    summary.put("status", "error");
                    summary.put("error", f.error());
                } else if (ev instanceof RunEvent.RunAborted) {
                    summary.put("status", "aborted");
                }
            });
        } catch (RuntimeException e) {
            log.error("run {} crashed", item.runId(), e);
            summary.put("status", "error");
            summary.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
            broadcast(rt.key, "agent", Map.of("runId", item.runId(), "sessionKey", rt.key, "stream", "lifecycle",
                    "phase", "error", "error", summary.get("error")));
        } finally {
            CURRENT_SESSION.remove();
            synchronized (rt) { // same lock as chatSend's steer check: nothing slips in between
                List<String> late = new ArrayList<>();
                for (String s; (s = rt.rc.getInbox().poll()) != null; ) {
                    late.add(s);
                }
                if (!late.isEmpty() && !"aborted".equals(summary.get("status"))) {
                    // steer text that arrived after the run's last safe point becomes the next run, not lost
                    Queued next = new Queued(Texts.newId(), String.join("\n\n", late));
                    runs.put(next.runId(), new CompletableFuture<>());
                    rt.queue.addFirst(next);
                }
                rt.currentRun = null;
                rt.abort = null;
            }
            CompletableFuture<Map<String, Object>> f = runs.get(item.runId());
            if (f != null) {
                f.complete(summary);
            }
            sessionChanged(rt);
        }
    }

    public Map<String, Object> chatAbort(Map<String, Object> params) {
        SessionRuntime rt = runtime(resolveKey(str(params.get("sessionKey"))), false);
        int dropped = 0;
        String aborted;
        synchronized (rt) {
            if (Boolean.TRUE.equals(params.get("clearQueue"))) {
                dropped = rt.queue.size();
                for (Queued q : rt.queue) {
                    CompletableFuture<Map<String, Object>> f = runs.get(q.runId());
                    if (f != null) {
                        f.complete(Map.of("runId", q.runId(), "sessionKey", rt.key, "status", "cancelled", "text", ""));
                    }
                }
                rt.queue.clear();
            }
            aborted = rt.currentRun;
            if (rt.abort != null) {
                rt.abort.set();
            }
        }
        sessionChanged(rt);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("aborted", aborted);
        out.put("dropped", dropped);
        return out;
    }

    public Map<String, Object> waitRun(String runId, Double timeoutS) {
        CompletableFuture<Map<String, Object>> f = runs.get(runId);
        if (f == null) {
            throw new ProtocolException("not_found", "unknown run " + runId);
        }
        try {
            return timeoutS == null ? f.get() : f.get((long) (timeoutS * 1000), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return Map.of("runId", runId, "status", "running");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AbortedException();
        } catch (ExecutionException e) {
            return Map.of("runId", runId, "status", "error", "error", String.valueOf(e.getCause()));
        }
    }

    public Map<String, Object> history(String key) {
        SessionRuntime rt = runtime(resolveKey(key), false);
        RunContext rc = rt.rc;
        SessionEntity info = loop.getStore() != null ? loop.getStore().get(rt.key) : null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sessionKey", rt.key);
        out.put("title", info != null && info.getTitle() != null ? info.getTitle() : "");
        out.put("items", Protocol.historyItems(rc.getHistory()));
        out.put("status", rt.status());
        out.put("currentRun", rt.currentRun);
        out.put("queued", rt.queued());
        out.put("pending", pending.values().stream().filter(p -> p.sessionKey().equals(rt.key)).map(Pending::payload).toList());
        out.put("todos", rc.getTodos());
        out.put("stateVersion", rc.getHistory().size());
        out.put("usage", rc.getTotals());
        out.put("contextTokens", loop.contextTokens(rc));
        out.put("window", loop.window(rc));
        out.put("permissionMode", rc.getPermissionMode());
        Checkpoint cp = rc.getCheckpoint();
        out.put("compacted", cp != null ? cp.covered() : 0);
        return out;
    }

    public List<Map<String, Object>> listSessions(int limit) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        if (loop.getStore() != null) {
            for (SessionEntity s : loop.getStore().listRecent(limit, null)) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("sessionKey", s.getId());
                row.put("title", s.getTitle() == null ? "" : s.getTitle());
                row.put("updatedAt", s.getUpdatedAt());
                row.put("messages", s.getMessageCount());
                row.put("workspace", s.getWorkspace());
                row.put("status", "idle");
                out.put(s.getId(), row);
            }
        }
        sessions.forEach((key, rt) -> {
            Map<String, Object> row = out.computeIfAbsent(key, k -> {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("sessionKey", k);
                r.put("title", "");
                r.put("updatedAt", OffsetDateTime.now(ZoneOffset.UTC).toString());
                r.put("messages", rt.rc.getHistory().size());
                r.put("workspace", workspace.toString());
                return r;
            });
            row.put("status", rt.status());
        });
        return out.values().stream()
                .sorted(Comparator.comparing((Map<String, Object> r) -> String.valueOf(r.get("updatedAt"))).reversed())
                .limit(limit).toList();
    }

    public void deleteSession(String key) {
        SessionRuntime rt = sessions.remove(key);
        if (rt != null && rt.abort != null) {
            rt.abort.set();
        }
        if (loop.getStore() != null) {
            loop.getStore().delete(key);
        }
        if (loop.getApprovals() != null) {
            loop.getApprovals().resetSession(key);
        }
        broadcastAll("session", Map.of("sessionKey", key, "status", "deleted"));
    }

    public Map<String, Object> compact(String key, String guidance) {
        SessionRuntime rt = runtime(resolveKey(key), false);
        if (rt.currentRun != null) {
            throw new ProtocolException("busy", "session is running; compact after it finishes");
        }
        int before = loop.contextTokens(rt.rc);
        Checkpoint cp = loop.compact(rt.rc, guidance, null);
        if (cp == null) {
            return Map.of("compacted", false);
        }
        int after = loop.contextTokens(rt.rc);
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("sessionKey", rt.key);
        ev.put("runId", null);
        ev.put("beforeTokens", before);
        ev.put("afterTokens", after);
        broadcast(rt.key, "compaction", ev);
        return Map.of("compacted", true, "covered", cp.covered(), "beforeTokens", before, "afterTokens", after);
    }

    // ---------------------------------------------------------------- approvals / clarify
    String rootSession(String sessionId) {
        SubagentService mgr = loop.service(SubagentService.class);
        return mgr != null ? mgr.rootSession(sessionId) : sessionId;
    }

    /** A sub-agent's approval surfaces in the session the user is actually watching. */
    String approvalHandler(ApprovalRequest req) {
        String key = rootSession(req.sessionId());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("approvalId", req.id());
        payload.put("sessionKey", key);
        payload.put("runId", req.runId());
        payload.put("callId", req.callId());
        payload.put("tool", req.tool());
        payload.put("command", req.command());
        payload.put("summary", req.summary());
        payload.put("reason", req.reason());
        payload.put("rule", req.rule());
        payload.put("options", req.options());
        if (!key.equals(req.sessionId())) {
            payload.put("subSession", req.sessionId());
            payload.put("summary", "[子任务] " + req.summary());
        }
        Object answer = ask("approval", req.id(), key, payload);
        return ApprovalRequest.ALLOW_ONCE.equals(answer) || ApprovalRequest.ALLOW_SESSION.equals(answer)
                ? (String) answer : ApprovalRequest.DENY;
    }

    String clarifyHandler(String question, List<String> options) {
        String key = CURRENT_SESSION.get();
        if (key == null) {
            return null;
        }
        String cid = Texts.shortId(12);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("clarifyId", cid);
        payload.put("sessionKey", key);
        payload.put("question", question);
        payload.put("options", options);
        CompletableFuture<Object> f = CompletableFuture.supplyAsync(() -> ask("clarify", cid, key, payload),
                Executors.newVirtualThreadPerTaskExecutor());
        try {
            Object a = f.get((long) (loop.getConfig().getPermissions().getApprovalTimeoutS() * 1000), TimeUnit.MILLISECONDS);
            return a == null ? null : String.valueOf(a);
        } catch (TimeoutException | ExecutionException e) {
            Pending p = pending.remove(cid);
            if (p != null) {
                p.future().complete(null);
            }
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** Publish a request, block until answered or the session's run is aborted (→ null), then publish resolved. */
    Object ask(String kind, String pid, String key, Map<String, Object> payload) {
        CompletableFuture<Object> fut = new CompletableFuture<>();
        pending.put(pid, new Pending(kind, key, payload, fut));
        SessionRuntime rt = sessions.get(key);
        AbortSignal abort = rt != null ? rt.abort : null;
        Runnable onAbort = () -> fut.complete(null);
        if (abort != null) {
            abort.onAbort(onAbort);
        }
        Map<String, Object> req = new LinkedHashMap<>(payload);
        req.put("phase", "request");
        broadcast(key, kind, req);
        Object answer = null;
        try {
            answer = fut.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            answer = null;
        } finally {
            if (abort != null) {
                abort.removeListener(onAbort);
            }
            pending.remove(pid);
            if (!fut.isDone()) {
                fut.complete(null);
            }
        }
        Map<String, Object> resolved = new LinkedHashMap<>(payload);
        resolved.put("phase", "resolved");
        resolved.put("answer", answer);
        broadcast(key, kind, resolved);
        return answer;
    }

    public void respond(String kind, String pid, Object answer) {
        Pending p = pending.get(pid);
        if (p == null || !p.kind().equals(kind)) {
            throw new ProtocolException("not_found", "no pending " + kind + " " + pid + " (already answered or expired)");
        }
        if ("approval".equals(kind) && !((List<?>) p.payload().get("options")).contains(answer)) {
            throw new ProtocolException("bad_request", "choice must be one of " + p.payload().get("options"));
        }
        p.future().complete(answer);
    }

    public boolean isPending(String pid) {
        return pending.containsKey(pid);
    }

    public List<Map<String, Object>> pendingApprovals() {
        return pending.values().stream().filter(p -> "approval".equals(p.kind())).map(Pending::payload).toList();
    }

    // ---------------------------------------------------------------- config / models
    public Map<String, Object> configView() {
        ColoopConfig cfg = loop.getConfig();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("model", Map.of("primary", cfg.getModel().getPrimary(), "fallback", cfg.getModel().getFallback()));
        out.put("permissions", Map.of("mode", defaultMode(), "modes", PermissionPolicy.MODES,
                "approvalTimeoutS", cfg.getPermissions().getApprovalTimeoutS()));
        out.put("context", com.coloop.common.Json.convert(cfg.getContext(), Map.class));
        out.put("memory", com.coloop.common.Json.convert(cfg.getMemory(), Map.class));
        out.put("skills", com.coloop.common.Json.convert(cfg.getSkills(), Map.class));
        out.put("agent", com.coloop.common.Json.convert(cfg.getAgent(), Map.class));
        out.put("gateway", Map.of("bind", cfg.getGateway().getBind(), "port", cfg.getGateway().getPort(), "token", "***"));
        out.put("workspace", workspace.toString());
        return out;
    }

    public Map<String, Object> configSet(Map<String, Object> params) {
        String key = str(params.get("key"));
        Object value = params.get("value");
        ColoopConfig cfg = loop.getConfig();
        switch (key) {
            case "model.primary" -> switchModel(str(value));
            case "permissions.mode" -> {
                String mode = str(value).toLowerCase().replace('-', '_');
                if (!PermissionPolicy.MODES.containsKey(mode)) {
                    throw new ProtocolException("bad_request", "mode must be one of "
                            + String.join(", ", PermissionPolicy.MODES.keySet()));
                }
                cfg.getPermissions().setMode(mode);
                String sk = str(params.get("sessionKey"));
                Collection<SessionRuntime> targets = sk.isEmpty() ? sessions.values() : List.of(runtime(sk, true));
                targets.forEach(rt -> rt.rc.setPermissionMode(mode)); // frozen per run: applies from the next run
            }
            default -> throw new ProtocolException("bad_request", "settable keys: model.primary, permissions.mode");
        }
        if (Boolean.TRUE.equals(params.get("persist"))) {
            ColoopConfig disk = ConfigService.load();
            disk.getModel().setPrimary(cfg.getModel().getPrimary());
            disk.getPermissions().setMode(cfg.getPermissions().getMode());
            ConfigService.save(disk);
        }
        Map<String, Object> view = configView();
        broadcastAll("gateway", Map.of("phase", "config", "config", view));
        return view;
    }

    public void switchModel(String specArg) {
        String spec = ModelSpec.resolve(specArg, loop.getConfig().getModel().getPrimary());
        Provider provider;
        try {
            provider = providerFactory.apply(spec);
        } catch (ProviderConfigException e) {
            throw new ProtocolException("bad_request", e.getMessage());
        }
        ModelRouter old = loop.getRouter();
        loop.setRouter(new ModelRouter(Map.entry(spec, provider),
                old.getFallback().stream().filter(f -> !f.getKey().equals(spec)).toList(), old.getMaxRetries(),
                old.getBackoffBase()));
        loop.getConfig().getModel().setPrimary(spec);
    }

    public List<Map<String, Object>> models() {
        String spec = loop.getConfig().getModel().getPrimary();
        List<ModelInfo> models;
        try {
            models = CompletableFuture.supplyAsync(() -> modelLister.apply(spec), Executors.newVirtualThreadPerTaskExecutor())
                    .get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            models = null;
        }
        if (models == null || models.isEmpty()) {
            models = ProviderFactory.knownModels(spec);
        }
        String prov = ModelSpec.parse(spec).provider();
        List<Map<String, Object>> out = new ArrayList<>();
        for (ModelInfo m : models) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("spec", prov + ":" + m.id());
            row.put("id", m.id());
            row.put("description", m.description());
            row.put("contextLength", m.contextLength());
            row.put("current", (prov + ":" + m.id()).equals(spec));
            out.add(row);
        }
        if (out.stream().noneMatch(r -> Boolean.TRUE.equals(r.get("current")))) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("spec", spec);
            row.put("id", ModelSpec.parse(spec).model());
            row.put("description", "");
            row.put("contextLength", null);
            row.put("current", true);
            out.addFirst(row);
        }
        return out;
    }

    // ---------------------------------------------------------------- status / lifecycle
    public Map<String, Object> status() {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("server", Protocol.SERVER);
        s.put("version", ColoopHome.VERSION);
        s.put("uptimeS", Math.round((System.currentTimeMillis() - startedAt) / 100.0) / 10.0);
        s.put("clients", clients.size());
        s.put("draining", draining);
        s.put("model", loop.getConfig().getModel().getPrimary());
        Map<String, Object> active = new LinkedHashMap<>();
        sessions.forEach((k, rt) -> {
            if (!"idle".equals(rt.status())) {
                active.put(k, Map.of("status", rt.status(), "queued", rt.queued()));
            }
        });
        s.put("sessions", active);
        s.put("pending", pending.size());
        return s;
    }

    /** Stop accepting work, let running turns finish within {@code graceS}, then abort the rest. */
    public void shutdown(double graceS, Consumer<Double> beforeDrain) {
        draining = true;
        broadcastAll("gateway", Map.of("phase", "draining"));
        if (beforeDrain != null) {
            beforeDrain.accept(graceS);
        }
        List<Thread> workers = new ArrayList<>();
        for (SessionRuntime rt : sessions.values()) {
            synchronized (rt) {
                rt.queue.clear();
                if (rt.collectTimer != null) {
                    rt.collectTimer.cancel(false);
                }
                if (rt.worker != null) {
                    workers.add(rt.worker);
                }
            }
        }
        long deadline = System.currentTimeMillis() + (long) (graceS * 1000);
        for (Thread w : workers) {
            try {
                w.join(Math.max(1, deadline - System.currentTimeMillis()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        sessions.values().forEach(rt -> {
            if (rt.abort != null) {
                rt.abort.set();
            }
        });
        for (Thread w : workers) {
            try {
                w.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        runs.values().forEach(f -> f.complete(Map.of("status", "cancelled")));
        broadcastAll("gateway", Map.of("phase", "stop"));
        timers.shutdownNow();
    }

    static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
