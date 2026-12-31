package com.coloop.channel.core;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import com.coloop.gateway.protocol.Connection;
import com.coloop.gateway.service.GatewayService;
import com.coloop.plugin.HookBus;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * Bridges channel adapters to the gateway. Each external conversation (channel, peer) maps to one gateway session
 * {@code ch-<channel>-<peer>}. The router attaches as an in-process client and turns gateway events into channel
 * messages:
 * <ul>
 *   <li>assistant deltas → one reply message, edited at most every {@code editIntervalS} (adapters with edit
 *       support) or sent once at the end; the model's reasoning goes along for adapters that show it</li>
 *   <li>approval requests → buttons (telegram) or a text prompt answered in words ({@link #isApproval})</li>
 *   <li>{@link #deliver} for cron results</li>
 * </ul>
 */
@Slf4j
public class ChannelRouter implements Connection {
    private static final Pattern SAFE = Pattern.compile("[^A-Za-z0-9_.-]");
    private static final Pattern NEGATIVE = Pattern.compile("不|别|拒|否|取消|no|deny|cancel");
    private static final Pattern AFFIRMATIVE =
            Pattern.compile("(?:允许|同意|可以|确认|执行|继续|好的|好|行|吧|的|请|yes|y|ok|okay|allow|approve)+");
    private static final Pattern NON_WORD = Pattern.compile("[\\W_]+", Pattern.UNICODE_CHARACTER_CLASS);

    private final GatewayService gw;
    @Getter
    private final Map<String, ChannelAdapter> adapters;
    private final double editIntervalS;
    private final HookBus hooks;
    /** session key → (channel, peer) */
    private final Map<String, String[]> peers = new ConcurrentHashMap<>();
    /** run id → reply being streamed */
    private final Map<String, Reply> replies = new ConcurrentHashMap<>();
    /** session key → approval id awaiting a text answer */
    private final Map<String, String> pendingText = new ConcurrentHashMap<>();
    private GatewayService.ClientInfo client;

    static final class Reply {
        final String channel;
        final String peer;
        final StringBuilder text = new StringBuilder();
        String messageId;
        long lastEdit;
        /** thinking of the current round (the last round's is kept for the final answer) */
        final StringBuilder reasoning = new StringBuilder();
        Long roundStart;
        Long roundEnd;
        long reasoningMs;

        Reply(String channel, String peer) {
            this.channel = channel;
            this.peer = peer;
        }
    }

    public ChannelRouter(GatewayService gw, Map<String, ChannelAdapter> adapters, double editIntervalS, HookBus hooks) {
        this.gw = gw;
        this.adapters = new LinkedHashMap<>(adapters);
        this.editIntervalS = editIntervalS;
        this.hooks = hooks;
    }

    public static String sessionKey(String channel, String peerId) {
        String safe = SAFE.matcher(peerId).replaceAll("_");
        return "ch-" + channel + "-" + safe.substring(0, Math.min(64, safe.length()));
    }

    /**
     * Whether a free-text answer to an approval prompt means "allow". Punctuation and brackets are ignored
     * ("「允许」执行" → allow); any negation denies; the rest must be affirmative words only, so anything unclear
     * is a denial.
     */
    public static boolean isApproval(String text) {
        String t = NON_WORD.matcher(text.toLowerCase()).replaceAll("");
        return !t.isEmpty() && !NEGATIVE.matcher(t).find() && AFFIRMATIVE.matcher(t).matches();
    }

    @Override
    public String id() {
        return "channels";
    }

    // ---------------------------------------------------------------- lifecycle
    public void start() {
        client = gw.attach(this, "channels", "");
        adapters.forEach((name, a) -> {
            if (a instanceof ButtonCallbacks b) {
                b.setOnCallback(this::onButton);
            }
            try {
                a.start(this::onInbound);
                log.info("channel {} started", name);
            } catch (Exception e) {
                log.error("channel {} failed to start: {}", name, e.getMessage());
            }
        });
    }

    public void stop() {
        adapters.values().forEach(a -> {
            try {
                a.stop();
            } catch (RuntimeException e) {
                log.debug("stop {} failed", a.name(), e);
            }
        });
        gw.detach(this);
    }

    // ---------------------------------------------------------------- inbound
    public void onInbound(Inbound msg) {
        String key = sessionKey(msg.channel(), msg.peerId());
        peers.put(key, new String[]{msg.channel(), msg.peerId()});
        client.getSubscriptions().add(key);
        String text = msg.text();
        if (hooks != null && hooks.has("message_received")) {
            for (HookBus.Result r : hooks.call("message_received", text, Map.of("channel", msg.channel(), "peer", msg.peerId()))) {
                if (Boolean.TRUE.equals(r.value().get("cancel"))) {
                    return;
                }
                if (r.value().get("text") instanceof String s) {
                    text = s;
                }
            }
        }
        String aid = pendingText.remove(key);
        if (aid != null && gw.isPending(aid)) { // a text answer to a still-open approval prompt
            boolean allow = isApproval(text);
            String note = allow ? "已允许，继续执行。" : "已拒绝（收到的回复：" + truncate(text.strip(), 30) + "）";
            send(msg.channel(), msg.peerId(), Outbound.builder().text(note).done(true).build());
            try {
                gw.respond("approval", aid, allow ? "allow_once" : "deny");
            } catch (RuntimeException ignored) {
                // answered elsewhere in the meantime
            }
            return;
        }
        String t = text.strip();
        if (t.equals("/new") || t.equals("/reset")) {
            gw.deleteSession(key);
            send(msg.channel(), msg.peerId(), Outbound.builder().text("已开始新会话").done(true).build());
            return;
        }
        if (t.equals("/stop")) {
            try {
                gw.chatAbort(Map.of("sessionKey", key));
            } catch (RuntimeException ignored) {
                // no such session yet
            }
            return;
        }
        GatewayService.SessionRuntime rt = gw.getSessions().get(key);
        String mode = rt != null && rt.getCurrentRun() != null ? "steer" : "followup";
        gw.chatSend(client, Map.of("sessionKey", key, "text", text, "mode", mode));
        send(msg.channel(), msg.peerId(), Outbound.builder().text("").kind("typing").build());
    }

    /** data: {@code ap:<approvalId>:<choice>} */
    String onButton(String peerId, String data) {
        String[] parts = data.split(":");
        if (parts.length == 3 && parts[0].equals("ap")) {
            try {
                gw.respond("approval", parts[1], parts[2]);
                return Map.of("allow_once", "已允许", "allow_session", "本会话已允许", "deny", "已拒绝")
                        .getOrDefault(parts[2], "ok");
            } catch (RuntimeException e) {
                return truncate(String.valueOf(e.getMessage()), 60);
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- gateway events
    @Override
    @SuppressWarnings("unchecked")
    public void send(Map<String, Object> frame) {
        Object ev = frame.get("event");
        Map<String, Object> p = frame.get("payload") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        String key = String.valueOf(p.get("sessionKey"));
        String[] cp = peers.get(key);
        if (cp == null) {
            return;
        }
        if ("agent".equals(ev)) {
            agent(cp[0], cp[1], p);
        } else if ("approval".equals(ev) && "request".equals(p.get("phase"))) {
            approval(cp[0], cp[1], key, p);
        } else if ("approval".equals(ev) && "resolved".equals(p.get("phase"))
                && String.valueOf(p.get("approvalId")).equals(pendingText.get(key))) {
            pendingText.remove(key); // answered elsewhere (web console / CLI)
        } else if ("clarify".equals(ev) && "request".equals(p.get("phase"))) {
            try { // channels answer clarify with "no answer" for now
                gw.respond("clarify", String.valueOf(p.get("clarifyId")), null);
            } catch (RuntimeException ignored) {
                // expired
            }
        }
    }

    private void agent(String channel, String peer, Map<String, Object> p) {
        String run = String.valueOf(p.getOrDefault("runId", ""));
        Object stream = p.get("stream");
        Object phase = p.get("phase");
        ChannelAdapter adapter = adapters.get(channel);
        Reply rep = replies.computeIfAbsent(run, k -> new Reply(channel, peer));
        synchronized (rep) {
            if ("reasoning".equals(stream)) {
                long now = System.nanoTime();
                rep.roundStart = rep.roundStart != null ? rep.roundStart : now;
                rep.roundEnd = now;
                rep.reasoning.append(p.getOrDefault("delta", ""));
                if (adapter.supportsEdit() && elapsedSinceEdit(rep) >= editIntervalS) {
                    flush(rep, false);
                }
            } else if ("assistant".equals(stream)) {
                rep.text.append(p.getOrDefault("delta", ""));
                if (adapter.supportsEdit() && elapsedSinceEdit(rep) >= editIntervalS) {
                    flush(rep, false);
                }
            } else if ("tool".equals(stream) && "start".equals(phase)) {
                rep.reasoning.setLength(0); // a tool round is over: the next round thinks afresh
                rep.roundStart = null;
                rep.roundEnd = null;
            } else if ("lifecycle".equals(stream) && List.of("end", "error", "aborted").contains(phase)) {
                if ("end".equals(phase)) {
                    Object t = p.get("text");
                    if (t != null && !String.valueOf(t).isEmpty()) {
                        rep.text.setLength(0);
                        rep.text.append(t);
                    }
                } else if ("error".equals(phase)) {
                    String cur = rep.text.toString();
                    rep.text.setLength(0);
                    rep.text.append((cur + "\n\n⚠ 出错：" + p.getOrDefault("error", "")).strip());
                } else {
                    String cur = rep.text.toString();
                    rep.text.setLength(0);
                    rep.text.append((cur + "\n\n（已中断）").strip());
                }
                if (!rep.reasoning.isEmpty() && rep.roundStart != null) {
                    rep.reasoningMs = ((rep.roundEnd != null ? rep.roundEnd : rep.roundStart) - rep.roundStart) / 1_000_000;
                }
                flush(rep, true);
                replies.remove(run);
            }
        }
    }

    private static double elapsedSinceEdit(Reply rep) {
        return (System.nanoTime() - rep.lastEdit) / 1e9;
    }

    private void flush(Reply rep, boolean fin) {
        ChannelAdapter adapter = adapters.get(rep.channel);
        String text = rep.text.toString();
        if (fin && hooks != null && hooks.has("message_sending")) {
            for (HookBus.Result r : hooks.call("message_sending", text, Map.of("channel", rep.channel, "peer", rep.peer))) {
                if (Boolean.TRUE.equals(r.value().get("cancel"))) {
                    return;
                }
                if (r.value().get("text") instanceof String s) {
                    text = s;
                }
            }
        }
        String reasoning = adapter.supportsReasoning() ? rep.reasoning.toString() : "";
        if (text.isBlank() && reasoning.isEmpty()) {
            return;
        }
        rep.lastEdit = System.nanoTime();
        Outbound.OutboundBuilder b = Outbound.builder().text(text).done(fin).reasoning(reasoning)
                .reasoningMs(adapter.supportsReasoning() ? rep.reasoningMs : 0);
        if (adapter.supportsEdit()) {
            if (rep.messageId == null) {
                rep.messageId = send(rep.channel, rep.peer, b.build());
            } else {
                send(rep.channel, rep.peer, b.kind("edit").messageId(rep.messageId).build());
            }
        } else if (fin) {
            send(rep.channel, rep.peer, b.kind("final").build());
        }
    }

    @SuppressWarnings("unchecked")
    private void approval(String channel, String peer, String key, Map<String, Object> p) {
        Object cmd = p.get("command") != null ? p.get("command") : p.get("summary") != null ? p.get("summary") : p.get("tool");
        String text = "⚠ 需要确认（" + p.get("tool") + "）\n" + cmd + "\n原因：" + p.get("reason");
        ChannelAdapter adapter = adapters.get(channel);
        if (adapter instanceof ButtonCallbacks) {
            Map<String, String> labels = Map.of("allow_once", "允许本次", "allow_session", "本会话允许", "deny", "拒绝");
            List<String[]> buttons = ((List<String>) p.getOrDefault("options", List.of())).stream()
                    .map(o -> new String[]{labels.getOrDefault(o, o), "ap:" + p.get("approvalId") + ":" + o}).toList();
            send(channel, peer, Outbound.builder().text(text).buttons(buttons).done(true).build());
        } else {
            pendingText.put(key, String.valueOf(p.get("approvalId")));
            send(channel, peer, Outbound.builder().text(text + "\n回复“允许”继续执行；回复其他任何内容即拒绝。").done(true).build());
        }
    }

    private String send(String channel, String peer, Outbound msg) {
        try {
            return adapters.get(channel).send(peer, msg);
        } catch (Exception e) {
            log.warn("send to {}:{} failed: {}", channel, peer, e.getMessage());
            return null;
        }
    }

    // ---------------------------------------------------------------- cron delivery
    public String deliver(String channel, String peer, String text) throws Exception {
        ChannelAdapter adapter = adapters.get(channel);
        if (adapter == null) {
            throw new IllegalStateException("channel '" + channel + "' is not enabled");
        }
        adapter.send(peer, Outbound.fin(text));
        return channel + ":" + peer + " ok";
    }

    private static String truncate(String s, int n) {
        return s.length() <= n ? s : s.substring(0, n);
    }
}
