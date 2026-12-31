package com.coloop.security;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

import com.coloop.audit.service.AuditService;
import com.coloop.common.AbortedException;
import com.coloop.common.Texts;
import com.coloop.security.PermissionPolicy.Decision;
import com.coloop.security.PermissionPolicy.Verdict;
import com.coloop.tool.core.ToolContext;
import com.coloop.tool.core.ToolSpec;

import lombok.Getter;
import lombok.Setter;

/**
 * Applies the permission policy and asks a human when the verdict is ASK.
 * <ul>
 *   <li>hardline / read-only denials go back to the model with a clear reason</li>
 *   <li>"allow for this session" remembers {@code tool:rule}, so similar commands are not asked again</li>
 *   <li>denial breaker: after 3 consecutive human denials the model is told to stop and explain</li>
 *   <li>every non-trivial decision goes to the audit ledger (no command content)</li>
 * </ul>
 */
public class ApprovalService {
    public static final int DENIAL_BREAKER = 3;

    public record Outcome(boolean allowed, String message, Decision decision, String answer) {
    }

    private static final class SessionState {
        final Set<String> allowedKeys = new HashSet<>();
        int consecutiveDenials;
    }

    @Setter
    private volatile ApprovalHandler handler;
    @Getter
    @Setter
    private volatile double timeoutS;
    private final List<String> allow;
    private final AuditService audit;
    private final Map<String, SessionState> sessions = new ConcurrentHashMap<>();
    private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    public ApprovalService(ApprovalHandler handler, double timeoutS, List<String> allow, AuditService audit) {
        this.handler = handler;
        this.timeoutS = timeoutS;
        this.allow = allow == null ? List.of() : List.copyOf(allow);
        this.audit = audit;
    }

    private SessionState state(String sessionId) {
        return sessions.computeIfAbsent(sessionId, k -> new SessionState());
    }

    public void resetSession(String sessionId) {
        sessions.remove(sessionId);
    }

    public List<String> sessionAllowances(String sessionId) {
        return new TreeSet<>(state(sessionId).allowedKeys).stream().toList();
    }

    private void audit(String kind, ToolContext ctx, ToolSpec spec, String verdict, Decision d) {
        if (audit != null) {
            audit.record(kind, ctx.getSessionId(), ctx.getRunId(), spec.getName(), verdict, d.rule(), d.reason());
        }
    }

    public Outcome authorize(ToolSpec spec, Map<String, Object> args, ToolContext ctx, String callId) {
        Path ws = ctx.getWorkspace();
        Decision d = PermissionPolicy.decide(spec, args, ctx.getPermissionMode(), ws, allow);
        if (d.verdict() == Verdict.ALLOW) {
            return new Outcome(true, "", d, null);
        }
        if (d.verdict() == Verdict.DENY) {
            audit("policy_deny", ctx, spec, "deny", d);
            String msg = "read_only".equals(d.rule())
                    ? "denied by permission mode (read_only): " + d.reason() + ". Tell the user this needs a different permission mode."
                    : "blocked by safety policy — " + d.reason() + ". This operation is never allowed; "
                    + "do not try to work around it. Explain to the user instead.";
            return new Outcome(false, msg, d, null);
        }
        SessionState state = state(ctx.getSessionId());
        String key = spec.getName() + ":" + d.rule();
        synchronized (state) {
            if (state.allowedKeys.contains(key)) {
                audit("approval", ctx, spec, "allow_session_cached", d);
                return new Outcome(true, "", d, ApprovalRequest.ALLOW_SESSION);
            }
        }
        String command = PermissionPolicy.commandOf(spec, args);
        String summary = command != null ? command : args.entrySet().stream()
                .map(e -> Texts.truncate(e.getKey() + "=" + e.getValue(), 80)).collect(Collectors.joining(", "));
        ApprovalRequest req = new ApprovalRequest(Texts.shortId(12), ctx.getRunId(), ctx.getSessionId(), callId,
                spec.getName(), d.rule(), d.reason(), command, summary, ApprovalRequest.DEFAULT_OPTIONS);
        String answer = ask(req, ctx.getSessionId());
        audit("approval", ctx, spec, answer, d);

        synchronized (state) {
            if (ApprovalRequest.ALLOW_ONCE.equals(answer) || ApprovalRequest.ALLOW_SESSION.equals(answer)) {
                state.consecutiveDenials = 0;
                if (ApprovalRequest.ALLOW_SESSION.equals(answer)) {
                    state.allowedKeys.add(key);
                }
                return new Outcome(true, "", d, answer);
            }
            state.consecutiveDenials++;
            String msg = switch (answer) {
                case "non_interactive" -> "needs human approval (" + d.reason() + ") but no one can approve in "
                        + "non-interactive mode. Do not retry; tell the user to rerun with --yes or a different "
                        + "permission mode if intended.";
                case ApprovalRequest.TIMEOUT -> "approval timed out (" + d.reason() + "); treated as denied. "
                        + "Do not retry the same operation.";
                default -> "denied by the user (" + d.reason() + "). Don't retry it for this request; choose a safer "
                        + "approach or ask the user how to proceed. If the user later explicitly asks for it again, "
                        + "you may call it again — they will be asked to approve it again.";
            };
            if (state.consecutiveDenials >= DENIAL_BREAKER) {
                msg += " The user has now denied " + state.consecutiveDenials + " operations in a row: STOP attempting "
                        + "risky operations, explain what you were trying to do and why, and wait for instructions.";
            }
            return new Outcome(false, msg, d, answer);
        }
    }

    /** One prompt per session at a time; human time is bounded by {@code timeoutS}. */
    private String ask(ApprovalRequest req, String sessionId) {
        ApprovalHandler h = handler;
        if (h == null) {
            return "non_interactive";
        }
        ReentrantLock lock = locks.computeIfAbsent(sessionId, k -> new ReentrantLock());
        try {
            lock.lockInterruptibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AbortedException();
        }
        var exec = Executors.newVirtualThreadPerTaskExecutor();
        try {
            Future<String> f = exec.submit(() -> h.ask(req));
            try {
                String a = f.get((long) (timeoutS * 1000), TimeUnit.MILLISECONDS);
                return a == null ? ApprovalRequest.DENY : a;
            } catch (TimeoutException e) {
                f.cancel(true);
                return ApprovalRequest.TIMEOUT;
            } catch (InterruptedException e) {
                f.cancel(true);
                Thread.currentThread().interrupt();
                throw new AbortedException();
            } catch (ExecutionException e) {
                return ApprovalRequest.DENY;
            }
        } finally {
            exec.shutdownNow(); // never wait for a handler that ignores interruption
            lock.unlock();
        }
    }
}
