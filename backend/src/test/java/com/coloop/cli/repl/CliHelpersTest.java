package com.coloop.cli.repl;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.coloop.agent.event.RunEvent;
import com.coloop.agent.model.UsageMeter;
import com.coloop.cli.CliSupport;
import com.coloop.cli.term.Ansi;
import com.coloop.gateway.service.GatewayProcess;
import com.coloop.security.PermissionPolicy;

/** CLI 纯函数：宽度计算、退出汇总、斜杠命令补全、事件 JSON、网关地址判断等。 */
class CliHelpersTest {
    @TempDir
    Path tmp;

    @Test
    void ansiWidthFitAndPadHandleCjk() {
        Ansi.setEnabled(false);
        assertThat(Ansi.width("abc")).isEqualTo(3);
        assertThat(Ansi.width("中文ab")).isEqualTo(6); // 宽字符占 2 列
        assertThat(Ansi.width("\u001b[31mred\u001b[0m")).isEqualTo(3); // 转义序列不计
        assertThat(Ansi.fit("一二三四五", 5)).isEqualTo("一二…");
        assertThat(Ansi.fit("abc", 5)).isEqualTo("abc");
        assertThat(Ansi.width(Ansi.pad("中文", 10))).isEqualTo(10);
        assertThat(Ansi.pad("中文", 10)).startsWith("中文   ");
        assertThat(Ansi.width(Ansi.pad("abcdefghijkl", 6))).isEqualTo(6);
    }

    @Test
    void exitSummaryFormatsDurationsAndResumeHints() {
        Ansi.setEnabled(false);
        assertThat(ExitSummary.duration(9.46)).isEqualTo("9.5s");
        assertThat(ExitSummary.duration(125)).isEqualTo("2m 5.0s");
        assertThat(ExitSummary.duration(3725)).isEqualTo("1h 2m 5s");
        UsageMeter m = new UsageMeter();
        m.addApiSeconds(3.2);
        m.addCodeChanges(12, 3);
        m.model("hunyuan:hy4").setInputTokens(1500);
        m.model("hunyuan:hy4").setOutputTokens(20);
        String text = ExitSummary.build(m, 5.0, "abc123", true, Path.of("").toAbsolutePath());
        assertThat(text).contains("Total duration (API):").contains("3.2s").contains("5.0s")
                .contains("12 lines added, 3 lines removed").contains("hunyuan:hy4:").contains("1,500 input, 20 output")
                .contains("coloop chat --resume=abc123").contains("coloop chat -c").doesNotContain(" -w ");
        String withWs = ExitSummary.build(new UsageMeter(), 1, null, false, Path.of("/tmp/some dir"));
        assertThat(withWs).doesNotContain("resume").doesNotContain("coloop chat");
        assertThat(ExitSummary.build(new UsageMeter(), 1, null, true, Path.of("/tmp/some dir")))
                .contains("coloop chat -c -w '/tmp/some dir'");
    }

    @Test
    void slashCompleterResolvesPrefixes() {
        SlashCompleter c = new SlashCompleter(SlashCompleter.COMMANDS, List::of, PermissionPolicy.MODES);
        assertThat(c.resolve("/mo")).isEqualTo("/model");
        assertThat(c.resolve("/mo hy4 --default")).isEqualTo("/model hy4 --default");
        assertThat(c.resolve("/model")).isEqualTo("/model");
        assertThat(c.resolve("/qu")).isEqualTo("/qu"); // "/quit" 是别名，不在补全表里：保持不变
        assertThat(c.resolve("/hel")).isEqualTo("/help");
        assertThat(c.resolve("/tmp/x 是什么")).isEqualTo("/tmp/x 是什么");
        assertThat(c.resolve("hello")).isEqualTo("hello");
        assertThat(SlashCompleter.COMMANDS).containsKeys("/model", "/memory", "/usage", "/exit");
    }

    @Test
    void eventMapUsesSnakeCaseAndNestsSubagentEvents() {
        Map<String, Object> started = CliSupport.eventMap(new RunEvent.ToolStarted("r1", "c1", "read_file", "{}"));
        assertThat(started).containsEntry("kind", "tool_started").containsEntry("run_id", "r1").containsEntry("call_id", "c1")
                .containsEntry("args_summary", "{}");
        RunEvent.ToolFinished fin = new RunEvent.ToolFinished("r1", "c1", true, "ok", 5);
        assertThat(CliSupport.eventMap(fin)).containsEntry("kind", "tool_finished").containsEntry("duration_ms", 5L)
                .containsEntry("result_preview", "ok");
        RunEvent sub = new RunEvent.SubagentEvent("r1", new RunEvent.MessageDelta("r2", "hi"), Map.of("depth", 1));
        Map<String, Object> m = CliSupport.eventMap(sub);
        assertThat(m).containsEntry("kind", "subagent_event").containsKey("meta");
        assertThat(m.get("event").toString()).contains("message_delta").contains("hi");
        assertThat(CliSupport.eventMap(new RunEvent.RunFinished("r1", "done", Map.of("turns", 2))))
                .containsEntry("kind", "run_finished").containsEntry("text", "done");
    }

    @Test
    void gatewayUrlsAndLoopback() {
        assertThat(GatewayProcess.isLoopback("127.0.0.1")).isTrue();
        assertThat(GatewayProcess.isLoopback("localhost")).isTrue();
        assertThat(GatewayProcess.isLoopback("::1")).isTrue();
        assertThat(GatewayProcess.isLoopback("0.0.0.0")).isFalse();
        assertThat(GatewayProcess.isLoopback("192.168.1.5")).isFalse();
        assertThat(GatewayProcess.isLoopback("example.com")).isFalse();
        assertThat(GatewayProcess.dashboardUrl("0.0.0.0", 18790, "a b")).isEqualTo("http://127.0.0.1:18790/#token=a+b");
        assertThat(GatewayProcess.newToken()).isNotBlank().isNotEqualTo(GatewayProcess.newToken());
    }

    @Test
    void pickerRenderingFitsWidth() {
        Ansi.setEnabled(false);
        List<Picker.Row> rows = List.of(new Picker.Row("允许本次"), new Picker.Row("拒绝", "告诉模型换一种做法"));
        List<String> lines = Picker.render("允许执行吗？", rows, 1, 40);
        assertThat(lines).hasSize(4);
        assertThat(lines.getFirst()).isEqualTo("允许执行吗？");
        assertThat(lines.get(1)).startsWith("  1. 允许本次");
        assertThat(lines.get(2)).startsWith("❯ 2. 拒绝");
        assertThat(lines).allMatch(l -> Ansi.width(l) <= 39);
    }

    @Test
    void bannerBoxAndRecentActivity() throws Exception {
        Ansi.setEnabled(false);
        Path hist = tmp.resolve("history");
        Files.writeString(hist, "1000:first question\n2000:second\n3000:second\\ncontinued\n4000:/usage\n");
        assertThat(Banner.recentActivity(hist, 3)).containsExactly("/usage", "second continued", "second");
        for (int width : new int[]{100, 60}) {
            List<String> lines = Banner.render("0.1.0", "hy4 · auto", Path.of("/tmp/ws"), List.of("hi"), width);
            assertThat(lines.getFirst()).contains("Coloop v0.1.0");
            assertThat(lines).allMatch(l -> Ansi.width(l) == width); // 所有行宽度一致，边框对齐
            assertThat(lines.size()).isGreaterThan(10);
        }
    }

    @Test
    void plainScreenWritesLines() {
        StringWriter out = new StringWriter();
        try (Screen s = Screen.plain(new PrintWriter(out, true))) {
            assertThat(s.interactive()).isFalse();
            s.println("a");
            s.print("b");
            s.eraseUp(3); // 非交互模式无效
        }
        assertThat(out.toString()).isEqualTo("a\nb");
    }
}
