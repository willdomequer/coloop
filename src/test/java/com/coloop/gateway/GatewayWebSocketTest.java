package com.coloop.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

import com.coloop.ColoopApplication;
import com.coloop.app.GatewayRuntime;
import com.coloop.channel.webhook.WebhookChannel;
import com.coloop.config.ColoopConfig;
import com.coloop.config.ConfigService;
import com.coloop.gateway.client.GatewayClient;
import com.coloop.llm.model.LlmEvent;
import com.coloop.llm.provider.FakeProvider;
import com.coloop.llm.provider.ProviderFactory;

/** Real Spring Boot + Tomcat on a random port; protocol exercised through a WebSocket client. */
class GatewayWebSocketTest {
    @TempDir
    static Path home;
    static ConfigurableApplicationContext ctx;
    static String url;
    static int port;
    static final String TOKEN = "test-token-123";
    static final FakeProvider FAKE = new FakeProvider(List.of(), 0);
    static final List<Map<String, Object>> received = new CopyOnWriteArrayList<>();
    static com.sun.net.httpserver.HttpServer sink;

    @BeforeAll
    static void start() throws Exception {
        System.setProperty("coloop.home", home.toString());
        sink = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        sink.createContext("/hook", ex -> {
            byte[] body = ex.getRequestBody().readAllBytes();
            Map<String, Object> m = com.coloop.common.Json.readMap(new String(body, StandardCharsets.UTF_8));
            m.put("sig_ok", WebhookChannel.verify("s3cret", body, ex.getRequestHeaders().getFirst(WebhookChannel.SIG_HEADER)));
            received.add(m);
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        sink.start();
        ColoopConfig cfg = new ColoopConfig();
        cfg.getModel().setPrimary("fake:m");
        cfg.getGateway().setToken(TOKEN);
        cfg.getChannels().getWebhook().setEnabled(true);
        cfg.getChannels().getWebhook().setSecretEnv("COLOOP_TEST_NO_SUCH_ENV");
        cfg.getChannels().getWebhook().setOutboundUrl("http://127.0.0.1:" + sink.getAddress().getPort() + "/hook");
        ConfigService.save(cfg, home.resolve("coloop.toml"));
        ProviderFactory.PLUGIN_PROVIDERS.put("fake", s -> FAKE);
        ctx = new SpringApplicationBuilder(ColoopApplication.class).web(org.springframework.boot.WebApplicationType.SERVLET)
                .run("--coloop.mode=gateway", "--server.port=0", "--server.address=127.0.0.1",
                        "--coloop.workspace=" + home, "--coloop.db=" + home.resolve("state.db"));
        port = ((WebServerApplicationContext) ctx).getWebServer().getPort();
        url = GatewayClient.wsUrl("127.0.0.1", port);
    }

    @AfterAll
    static void stop() {
        ctx.close();
        sink.stop(0);
        ProviderFactory.PLUGIN_PROVIDERS.remove("fake");
    }

    GatewayClient client(String name) throws Exception {
        GatewayClient c = new GatewayClient(url, TOKEN, name);
        c.connect();
        return c;
    }

    @Test
    void badTokenRejected() {
        GatewayClient c = new GatewayClient(url, "wrong", "x");
        assertThatThrownBy(c::connect).hasMessageContaining("unauthorized");
        c.close();
    }

    @Test
    void helloChatAndSecondClientSeesSameStream() throws Exception {
        FAKE.add(List.of("你", "好"));
        try (GatewayClient a = client("a"); GatewayClient b = client("b")) {
            assertThat(a.getHello().get("protocol")).isEqualTo(1);
            String key = (String) a.request("sessions.create", Map.of()).get("sessionKey");
            b.request("chat.history", Map.of("sessionKey", key));
            var r = a.request("chat.send", Map.of("sessionKey", key, "text", "hi"));
            var w = a.request("agent.wait", Map.of("runId", r.get("runId"), "timeoutMs", 10_000), 15);
            assertThat(w.get("text")).isEqualTo("你好");
            TestConn.until(() -> b.getEvents().stream().anyMatch(f -> f.toString().contains("phase=end")), 3000);
            var h = a.request("chat.history", Map.of("sessionKey", key));
            assertThat((List<?>) h.get("items")).hasSize(2);
            var list = a.request("sessions.list", Map.of());
            assertThat(list.get("sessions").toString()).contains(key);
        }
    }

    @Test
    void approvalRoundTripOverWebSocket() throws Exception {
        Files.writeString(home.resolve("v.txt"), "x");
        FAKE.add(List.of(new LlmEvent.ToolCall("c1", "exec", Map.of("command", "rm v.txt"))));
        FAKE.add(List.of("removed"));
        try (GatewayClient c = client("c")) {
            c.onEvent(f -> {
                Map<?, ?> p = (Map<?, ?>) f.get("payload");
                if ("approval".equals(f.get("event")) && "request".equals(p.get("phase"))) {
                    try {
                        c.request("approval.respond", Map.of("approvalId", p.get("approvalId"), "choice", "allow_once"));
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            });
            var r = c.request("chat.send", Map.of("sessionKey", "ws-approve", "text", "delete v.txt"));
            var w = c.request("agent.wait", Map.of("runId", r.get("runId"), "timeoutMs", 10_000), 15);
            assertThat(w.get("text")).isEqualTo("removed");
            assertThat(home.resolve("v.txt")).doesNotExist();
        }
    }

    @Test
    void methodCoverageAndErrors() throws Exception {
        try (GatewayClient c = client("m")) {
            assertThat(c.request("health", Map.of())).containsEntry("ok", true);
            assertThat(c.request("status", Map.of())).containsKey("uptimeS");
            assertThat(c.request("config.get", Map.of()).get("gateway").toString()).contains("token=***");
            assertThat(c.request("models.list", Map.of()).get("models").toString()).contains("fake:m");
            assertThat(c.request("skills.list", Map.of()).get("skills").toString()).contains("write-skill");
            assertThat(c.request("memory.list", Map.of())).containsEntry("enabled", true);
            assertThat(c.request("plugins.list", Map.of())).containsKey("plugins");
            var job = c.request("cron.add", Map.of("schedule", "every 5m", "prompt", "check disk", "name", "disk"));
            assertThat(job.get("describe")).isEqualTo("每 5 分钟");
            assertThat(c.request("cron.list", Map.of()).get("jobs").toString()).contains("check disk");
            c.request("cron.remove", Map.of("id", job.get("id")));
            assertThatThrownBy(() -> c.request("nope.method", Map.of())).hasMessageContaining("unknown_method");
            assertThatThrownBy(() -> c.request("chat.send", Map.of("text", ""))).hasMessageContaining("bad_request");
            assertThatThrownBy(() -> c.request("cron.add", Map.of("schedule", "every 5s", "prompt", "x")))
                    .hasMessageContaining("at least");
        }
    }

    @Test
    void httpHealthConsoleAndWebhookDisabledWithoutSecret() throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        var health = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/health")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(health.body()).contains("\"ok\":true");
        var page = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/chat/abc")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).containsAnyOf("Coloop Gateway is running", "<div id=\"app\">");
        var asset = java.util.regex.Pattern.compile("/assets/[\\w.-]+\\.js").matcher(page.body());
        if (asset.find()) { // console built → hashed assets are served as static resources
            var js = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + asset.group())).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(js.statusCode()).isEqualTo(200);
        }
        var hook = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/channels/webhook"))
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(hook.statusCode()).isEqualTo(404); // secret env not set → channel disabled
        assertThat(ctx.getBean(GatewayRuntime.class).getChannels()).isNull();
    }
}
