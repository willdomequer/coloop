package com.coloop.cli.command;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;

import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.ContextClosedEvent;

import com.coloop.ColoopApplication;
import com.coloop.cli.CliSupport;
import com.coloop.cli.term.Ansi;
import com.coloop.common.ColoopHome;
import com.coloop.config.ColoopConfig;
import com.coloop.gateway.client.GatewayClient;
import com.coloop.gateway.service.GatewayProcess;

import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/** {@code coloop gateway start|status|stop}：常驻网关（WebSocket + Web 控制台）。 */
@Command(name = "gateway", description = "Run and manage the long-lived gateway (WebSocket + web console).",
        subcommands = {GatewayCommand.Start.class, GatewayCommand.Status.class, GatewayCommand.Stop.class})
public class GatewayCommand implements Callable<Integer> {
    @Override
    public Integer call() {
        new picocli.CommandLine(this).usage(System.out);
        return 0;
    }

    /** 连接正在运行的网关，调用一次 RPC。 */
    static Map<String, Object> call(String method, Map<String, Object> params) {
        GatewayProcess.Running info = GatewayProcess.readRunning()
                .orElseThrow(() -> new CliSupport.CliExit(1, "gateway: not running (start it with `coloop gateway start`)"));
        ColoopConfig cfg = CliSupport.loadConfig();
        GatewayClient c = new GatewayClient(GatewayClient.wsUrl(info.host(), info.port()), cfg.getGateway().getToken(), "cli");
        try {
            c.connect();
            return c.request(method, params);
        } catch (Exception e) {
            throw new CliSupport.CliExit(1, String.valueOf(e.getMessage()));
        } finally {
            c.close();
        }
    }

    static void open(String url) {
        String os = System.getProperty("os.name", "").toLowerCase();
        List<String> cmd = os.contains("mac") ? List.of("open", url)
                : os.contains("win") ? List.of("rundll32", "url.dll,FileProtocolHandler", url) : List.of("xdg-open", url);
        try {
            new ProcessBuilder(cmd).inheritIO().start();
        } catch (java.io.IOException ignored) {
            // 没有浏览器：URL 已经打印出来了
        }
    }

    @Command(name = "start", description = "Run the gateway in the foreground (Ctrl+C drains running turns, then stops).")
    public static class Start implements Callable<Integer> {
        @Option(names = {"-w", "--workspace"}, description = "working directory for agent runs")
        Path workspace = Path.of(".");
        @Option(names = "--host", description = "bind address (default from config: 127.0.0.1)")
        String host;
        @Option(names = "--port", description = "port (default 18790)")
        Integer port;
        @Option(names = {"-m", "--model"}, description = "override primary model")
        String model;
        @Option(names = "--open", description = "open the web console in a browser")
        boolean openBrowser;
        @Option(names = {"-v", "--verbose"}, description = "web server info logs")
        boolean verbose;

        @Override
        public Integer call() throws Exception {
            ColoopConfig cfg = CliSupport.loadConfig();
            String h = host != null ? host : cfg.getGateway().getBind();
            int p = port != null ? port : cfg.getGateway().getPort();
            Optional<GatewayProcess.Running> running = GatewayProcess.readRunning();
            if (running.isPresent()) {
                throw new CliSupport.CliExit(1, "gateway already running (pid " + running.get().pid() + ") on "
                        + running.get().host() + ":" + running.get().port());
            }
            String token = GatewayProcess.ensureToken(cfg);
            if (!GatewayProcess.isLoopback(h)) {
                System.out.println(Ansi.yellow("⚠ binding to non-loopback address " + h + ": anyone who can reach it needs the "
                        + "token. Prefer an SSH tunnel or a reverse proxy with TLS."));
            }
            Path ws = workspace.toAbsolutePath().normalize();
            List<String> args = new ArrayList<>(List.of("--coloop.mode=gateway", "--server.port=" + p, "--server.address=" + h,
                    "--coloop.workspace=" + ws, "--spring.main.log-startup-info=false"));
            if (model != null) {
                args.add("--coloop.model=" + model);
            }
            if (verbose) {
                args.add("--logging.level.org.springframework.web=INFO");
            }
            ConfigurableApplicationContext ctx;
            try {
                ctx = new SpringApplicationBuilder(ColoopApplication.class).web(WebApplicationType.SERVLET)
                        .bannerMode(Banner.Mode.OFF).logStartupInfo(false).run(args.toArray(String[]::new));
            } catch (RuntimeException e) {
                Throwable root = e;
                while (root.getCause() != null) {
                    root = root.getCause();
                }
                throw new CliSupport.CliExit(1, "gateway failed to start: " + root.getMessage());
            }
            int actual = ((WebServerApplicationContext) ctx).getWebServer().getPort();
            CountDownLatch closed = new CountDownLatch(1);
            ctx.addApplicationListener(ev -> {
                if (ev instanceof ContextClosedEvent) {
                    GatewayProcess.removePid();
                    closed.countDown();
                }
            });
            GatewayProcess.writePid(h, actual);
            String url = GatewayProcess.dashboardUrl(h, actual, token);
            System.out.println(Ansi.bold("Coloop gateway") + " " + ColoopHome.VERSION + "  ws://" + h + ":" + actual + "/ws");
            System.out.println("  model " + (model != null ? model : cfg.getModel().getPrimary()) + " · workspace " + ws);
            System.out.println("  web console: " + url);
            if (openBrowser) {
                open(url);
            }
            closed.await(); // Ctrl+C / SIGTERM → Spring 关闭钩子会先把正在运行的轮次排空
            return 0;
        }
    }

    @Command(name = "status", description = "Show whether a gateway is running, and its live status.")
    public static class Status implements Callable<Integer> {
        @Override
        @SuppressWarnings("unchecked")
        public Integer call() {
            Optional<GatewayProcess.Running> info = GatewayProcess.readRunning();
            if (info.isEmpty()) {
                System.out.println("gateway: not running");
                return 1;
            }
            GatewayProcess.Running r = info.get();
            Map<String, Object> st;
            try {
                st = GatewayCommand.call("status", Map.of());
            } catch (CliSupport.CliExit e) {
                System.out.println("gateway pid " + r.pid() + " on " + r.host() + ":" + r.port() + " but not answering: " + e.getMessage());
                return 1;
            }
            System.out.println("gateway: running · pid " + r.pid() + " · " + r.host() + ":" + r.port() + " · up " + st.get("uptimeS")
                    + "s · " + st.get("clients") + " client(s) · model " + st.get("model"));
            ((Map<String, Object>) st.getOrDefault("sessions", Map.of())).forEach((key, v) -> {
                Map<String, Object> s = (Map<String, Object>) v;
                System.out.println("  " + com.coloop.common.Texts.truncate(key, 8) + "  " + s.get("status") + "  queued " + s.get("queued"));
            });
            return 0;
        }
    }

    @Command(name = "stop", description = "Stop the running gateway (graceful: running turns get up to 10 s).")
    public static class Stop implements Callable<Integer> {
        @Override
        public Integer call() {
            System.out.println(GatewayProcess.stopRunning(20) ? "gateway stopped" : "gateway: not running");
            return 0;
        }
    }

    @Command(name = "dashboard", description = "Print (and open) the web console URL of the running gateway, with the token "
            + "in the URL fragment.")
    public static class Dashboard implements Callable<Integer> {
        @Option(names = "--no-open", description = "only print the URL")
        boolean noOpen;

        @Override
        public Integer call() {
            ColoopConfig cfg = CliSupport.loadConfig();
            Optional<GatewayProcess.Running> info = GatewayProcess.readRunning();
            String h = info.map(GatewayProcess.Running::host).orElse(cfg.getGateway().getBind());
            int p = info.map(GatewayProcess.Running::port).orElse(cfg.getGateway().getPort());
            if (info.isEmpty()) {
                System.out.println(Ansi.yellow("gateway is not running; start it with: coloop gateway start"));
            }
            String token = cfg.getGateway().getToken();
            if (token == null || token.isBlank()) {
                throw new CliSupport.CliExit(1, "no gateway token yet; run coloop gateway start once");
            }
            String url = GatewayProcess.dashboardUrl(h, p, token);
            System.out.println(url);
            if (!noOpen && info.isPresent()) {
                open(url);
            }
            return 0;
        }
    }
}
