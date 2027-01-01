package com.coloop.cli;

import java.util.concurrent.Callable;

import com.coloop.cli.command.BasicCommands;
import com.coloop.cli.command.ChatCommand;
import com.coloop.cli.command.ExtensionCommands;
import com.coloop.cli.command.GatewayCommand;
import com.coloop.cli.command.RunCommand;
import com.coloop.cli.term.Ansi;
import com.coloop.common.ColoopHome;

import picocli.CommandLine;
import picocli.CommandLine.Command;

/** 命令行入口 {@code coloop}：解析参数并分派到各子命令；子命令只做参数处理与输出，逻辑在 service 层。 */
@Command(name = "coloop", mixinStandardHelpOptions = true, versionProvider = ColoopCli.Version.class,
        description = "Coloop — local-first AI agent runtime (Java edition)",
        subcommands = {BasicCommands.Version.class, BasicCommands.Init.class, RunCommand.class, ChatCommand.class,
                BasicCommands.Sessions.class, BasicCommands.Audit.class, GatewayCommand.class, GatewayCommand.Dashboard.class,
                ExtensionCommands.Cron.class, ExtensionCommands.Plugin.class, ExtensionCommands.Channels.class})
public final class ColoopCli implements Callable<Integer> {
    static final class Version implements CommandLine.IVersionProvider {
        @Override
        public String[] getVersion() {
            return new String[]{"coloop " + ColoopHome.VERSION + " (java)"};
        }
    }

    @Override
    public Integer call() {
        new CommandLine(this).usage(System.out);
        return 0;
    }

    public static int run(String[] args) {
        CommandLine cli = new CommandLine(new ColoopCli());
        cli.setExecutionExceptionHandler((e, cmd, parsed) -> {
            if (e instanceof CliSupport.CliExit exit) { // 预期内的失败：一行红字，不打印堆栈
                if (exit.getMessage() != null && !exit.getMessage().isEmpty()) {
                    System.err.println(Ansi.red(exit.getMessage()));
                }
                return exit.code();
            }
            System.err.println(Ansi.red(e.getClass().getSimpleName() + ": " + e.getMessage()));
            return 1;
        });
        return cli.execute(args);
    }
}
