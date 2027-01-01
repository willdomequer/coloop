package com.coloop.cli.command;

import java.nio.file.Path;
import java.util.concurrent.Callable;

import com.coloop.app.AgentRuntime;
import com.coloop.cli.CliSupport;
import com.coloop.cli.repl.RemoteRepl;
import com.coloop.cli.repl.Repl;
import com.coloop.cli.repl.Screen;
import com.coloop.config.ColoopConfig;
import com.coloop.gateway.client.GatewayClient;
import com.coloop.gateway.service.GatewayProcess;

import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/** {@code coloop chat}：交互式 REPL（默认进程内运行；--remote 连接 {@code coloop gateway start}）。 */
@Command(name = "chat", description = "Interactive REPL (in-process by default; --remote talks to `coloop gateway start`).")
public class ChatCommand implements Callable<Integer> {
    @Option(names = {"-w", "--workspace"}, description = "working directory")
    Path workspace = Path.of(".");
    @Option(names = {"-m", "--model"}, description = "override primary model")
    String model;
    @Option(names = {"-c", "--continue"}, description = "continue the latest session in this workspace")
    boolean cont;
    @Option(names = {"-r", "-s", "--resume", "--session"}, description = "resume a session by id (prefix ok)")
    String session;
    @Option(names = {"-p", "--permission-mode"}, description = "read_only | ask | auto | full")
    String permissionMode;
    @Option(names = "--remote", description = "connect to a running gateway instead of in-process")
    boolean remote;
    @Option(names = "--url", description = "gateway ws URL (default: the running local gateway)")
    String url;

    @Override
    public Integer call() throws Exception {
        if (remote || url != null) {
            return remote();
        }
        Path ws = workspace.toAbsolutePath().normalize();
        String mode = CliSupport.checkMode(permissionMode);
        try (CliSupport.Services s = CliSupport.open(); Screen screen = Screen.open()) {
            ColoopConfig cfg = s.config();
            if (mode != null) {
                cfg.getPermissions().setMode(mode);
            }
            String sid = CliSupport.resolveSession(s.sessions(), session, cont, ws);
            AgentRuntime rt = AgentRuntime.builder().config(cfg).workspace(ws).model(model).sessions(s.sessions())
                    .audit(s.audit()).cron(s.cron()).build();
            new Repl(rt.getLoop(), ws, cfg.getModel().getPrimary(), null, screen).run(sid);
            return 0;
        }
    }

    private int remote() throws Exception {
        ColoopConfig cfg = CliSupport.loadConfig();
        String target = url;
        if (target == null) {
            target = GatewayProcess.readRunning().map(r -> GatewayClient.wsUrl(r.host(), r.port()))
                    .orElse(GatewayClient.wsUrl(cfg.getGateway().getBind(), cfg.getGateway().getPort()));
        }
        String env = System.getenv("COLOOP_GATEWAY_TOKEN");
        String token = env != null && !env.isBlank() ? env : cfg.getGateway().getToken();
        GatewayClient client = new GatewayClient(target, token, "cli");
        try {
            client.connect();
        } catch (GatewayClient.RpcException e) {
            throw new CliSupport.CliExit(1, "gateway refused the connection: " + e.getMessage());
        } catch (Exception e) {
            throw new CliSupport.CliExit(1, "cannot reach gateway at " + target + " (" + e.getMessage()
                    + "); start it with: coloop gateway start");
        }
        try (Screen screen = Screen.open()) {
            new RemoteRepl(client, session, screen).run();
        } finally {
            client.close();
        }
        return 0;
    }
}
