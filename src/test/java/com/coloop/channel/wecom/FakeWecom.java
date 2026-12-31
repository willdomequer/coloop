package com.coloop.channel.wecom;

import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;
import org.apache.tomcat.websocket.server.WsSci;

import com.coloop.common.Json;
import com.coloop.common.Texts;

import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.Session;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpointConfig;

/** wss://openws.work.weixin.qq.com stand-in on embedded Tomcat: acks every request, records frames, pushes callbacks. */
final class FakeWecom implements AutoCloseable {
    final boolean authOk;
    final List<Map<String, Object>> frames = new CopyOnWriteArrayList<>();
    final AtomicInteger connections = new AtomicInteger();
    final AtomicInteger subscriptions = new AtomicInteger();
    private volatile Session session;
    private final Tomcat tomcat = new Tomcat();

    FakeWecom(boolean authOk) throws Exception {
        this.authOk = authOk;
        tomcat.setBaseDir(Files.createTempDirectory("fake-wecom").toString());
        tomcat.setPort(0);
        tomcat.getConnector().setProperty("address", "127.0.0.1");
        Context ctx = tomcat.addContext("", null);
        // the WebSocket upgrade runs in a filter, and filters only run when some servlet maps the request
        Tomcat.addServlet(ctx, "default", new jakarta.servlet.http.HttpServlet() { });
        ctx.addServletMappingDecoded("/", "default");
        ctx.addServletContainerInitializer(new WsSci(), null);
        ctx.addServletContainerInitializer((classes, sc) -> {
            try {
                ((ServerContainer) sc.getAttribute(ServerContainer.class.getName())).addEndpoint(
                        ServerEndpointConfig.Builder.create(Ep.class, "/").configurator(new ServerEndpointConfig.Configurator() {
                            @Override
                            public <T> T getEndpointInstance(Class<T> c) {
                                return c.cast(new Ep());
                            }
                        }).build());
            } catch (jakarta.websocket.DeploymentException e) {
                throw new IllegalStateException(e);
            }
        }, null);
        tomcat.start();
    }

    final class Ep extends Endpoint {
        @Override
        public void onOpen(Session s, EndpointConfig config) {
            connections.incrementAndGet();
            session = s;
            s.setMaxTextMessageBufferSize(1 << 20);
            s.addMessageHandler(String.class, raw -> onFrame(s, raw));
        }
    }

    @SuppressWarnings("unchecked")
    private void onFrame(Session s, String raw) {
        Map<String, Object> f = Json.readMap(raw);
        frames.add(f);
        Object rid = ((Map<String, Object>) f.get("headers")).get("req_id");
        boolean ok = !"aibot_subscribe".equals(f.get("cmd"))
                || (authOk && Map.of("bot_id", "BOT", "secret", "SEC").equals(f.get("body")));
        send(s, Map.of("headers", Map.of("req_id", rid), "errcode", ok ? 0 : 40058, "errmsg", ok ? "ok" : "invalid secret"));
        if ("aibot_subscribe".equals(f.get("cmd")) && ok) {
            subscriptions.incrementAndGet();
        }
    }

    private static void send(Session s, Map<String, Object> frame) {
        synchronized (s) {
            try {
                s.getBasicRemote().sendText(Json.write(frame));
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    String url() {
        return "ws://127.0.0.1:" + tomcat.getConnector().getLocalPort() + "/";
    }

    String push(Map<String, Object> body) {
        return push(body, "aibot_msg_callback");
    }

    String push(Map<String, Object> body, String cmd) {
        String rid = "cb_" + Texts.shortId(8);
        send(session, Map.of("cmd", cmd, "headers", Map.of("req_id", rid), "body", body));
        return rid;
    }

    void dropConnection() throws Exception {
        session.close();
    }

    List<Map<String, Object>> sent() {
        return sent("aibot_respond_msg");
    }

    List<Map<String, Object>> sent(String cmd) {
        return frames.stream().filter(f -> cmd.equals(f.get("cmd"))).toList();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> stream(Map<String, Object> frame) {
        return (Map<String, Object>) ((Map<String, Object>) frame.get("body")).get("stream");
    }

    @SuppressWarnings("unchecked")
    static String reqId(Map<String, Object> frame) {
        return String.valueOf(((Map<String, Object>) frame.get("headers")).get("req_id"));
    }

    List<Map<String, Object>> streams() {
        return sent().stream().map(FakeWecom::stream).toList();
    }

    List<String> contents() {
        return streams().stream().map(s -> String.valueOf(s.get("content"))).toList();
    }

    @Override
    public void close() throws Exception {
        tomcat.stop();
        tomcat.destroy();
    }
}
