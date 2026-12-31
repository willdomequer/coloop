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
 * 将 channel adapter 桥接到 gateway。每个外部会话 (channel, peer) 对应一个 gateway 会话
 * {@code ch-<channel>-<peer>}。router 以进程内客户端身份接入，把 gateway 事件转换为 channel
 * 消息：
 * <ul>
 *   <li>assistant delta → 一条回复消息，最多每 {@code editIntervalS} 编辑一次（支持编辑的 adapter），
 *       否则在结束时一次性发送；对能展示推理的 adapter 会附带模型的推理过程</li>
 *   <li>审批请求 → 按钮（telegram）或用文字作答的文本提示（{@link #isApproval}）</li>
 *   <li>{@link #deliver} 用于投递 cron 结果</li>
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
    /** 会话 key → (channel, peer) */
    private final Map<String, String[]> peers = new ConcurrentHashMap<>();
    /** run id → 正在流式输出的回复 */
    private final Map<String, Reply> replies = new ConcurrentHashMap<>();
    /** 会话 key → 等待文字答复的审批 id */
    private final Map<String, String> pendingText = new ConcurrentHashMap<>();
    private GatewayService.ClientInfo client;

    static final class Reply {
        final String channel;
        final String peer;
        final StringBuilder text = new StringBuilder();
        String messageId;
        long lastEdit;
        /** 当前轮次的思考内容（最后一轮的会保留给最终答案） */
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
     * 判断对审批提示的自由文本答复是否表示 "allow"。忽略标点和括号
     * （"「允许」执行" → allow）；任何否定词都视为拒绝；其余部分必须全是肯定词，因此任何不明确的答复
     * 都视为拒绝。
     */
    public static boolean isApproval(String text) {
        String t = NON_WORD.matcher(text.toLowerCase()).replaceAll("");
        return !t.isEmpty() && !NEGATIVE.matcher(t).find() && AFFIRMATIVE.matcher(t).matches();
    }

    @Override
    public String id() {
        return "channels";
    }

    // ---------------------------------------------------------------- 生命周期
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

    // ---------------------------------------------------------------- 入站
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
        if (aid != null && gw.isPending(aid)) { // 对仍未关闭的审批提示的文字答复
            boolean allow = isApproval(text);
            String note = allow ? "已允许，继续执行。" : "已拒绝（收到的回复：" + truncate(text.strip(), 30) + "）";
            send(msg.channel(), msg.peerId(), Outbound.builder().text(note).done(true).build());
            try {
                gw.respond("approval", aid, allow ? "allow_once" : "deny");
            } catch (RuntimeException ignored) {
                // 期间已在别处答复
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
                // 该会话尚不存在
            }
            return;
        }
        GatewayService.SessionRuntime rt = gw.getSessions().get(key);
        String mode = rt != null && rt.getCurrentRun() != null ? "steer" : "followup";
        gw.chatSend(client, Map.of("sessionKey", key, "text", text, "mode", mode));
        send(msg.channel(), msg.peerId(), Outbound.builder().text("").kind("typing").build());
    }

    /** 数据格式：{@code ap:<approvalId>:<choice>} */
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

    // ---------------------------------------------------------------- gateway 事件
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
            pendingText.remove(key); // 已在别处答复（web 控制台 / CLI）
        } else if ("clarify".equals(ev) && "request".equals(p.get("phase"))) {
            try { // 目前 channel 对 clarify 一律以 "no answer" 作答
                gw.respond("clarify", String.valueOf(p.get("clarifyId")), null);
            } catch (RuntimeException ignored) {
                // 已过期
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
                rep.reasoning.setLength(0); // 一轮工具调用结束：下一轮重新开始思考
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

    // ---------------------------------------------------------------- cron 投递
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
