package com.coloop.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.coloop.agent.Loops;
import com.coloop.agent.event.RunEvent;
import com.coloop.agent.model.RunContext;
import com.coloop.agent.service.AgentLoop;
import com.coloop.config.ColoopConfig;
import com.coloop.llm.model.LlmEvent;
import com.coloop.llm.provider.FakeProvider;
import com.coloop.llm.provider.ModelRouter;
import com.coloop.security.ApprovalService;
import com.coloop.skill.model.SkillException;
import com.coloop.skill.service.Frontmatter;
import com.coloop.skill.service.SkillService;
import com.coloop.skill.tool.SkillTools;
import com.coloop.tool.core.Tool;
import com.coloop.tool.core.ToolContext;
import com.coloop.tool.core.ToolRegistry;
import com.coloop.tool.core.ToolServices;

class SkillServiceTest {
    static final String SKILL_TEXT = "---\nname: weekly-report\ndescription: write the weekly report\n---\n\n1. Collect done items.\n";

    @TempDir
    Path tmp;

    static Path skill(Path root, String name, String desc, String body, String extra) throws Exception {
        Path d = root.resolve(name);
        Files.createDirectories(d);
        Files.writeString(d.resolve("SKILL.md"), "---\nname: " + name + "\ndescription: " + desc + "\n" + extra + "---\n\n"
                + body + "\n");
        return d;
    }

    static Path skill(Path root, String name, String desc) throws Exception {
        return skill(root, name, desc, "Step 1.", "");
    }

    @Test
    void parseFrontmatterForms() {
        Frontmatter.Parsed p = Frontmatter.parse("---\nname: x\ndescription: \"quoted: yes\"\nrequires_tools: [exec, web_fetch]\n"
                + "triggers:\n  - deploy\n  - 发布\nlong: >\n  folded\n  text\n---\n# Body\n");
        assertThat(p.meta()).containsEntry("name", "x").containsEntry("description", "quoted: yes")
                .containsEntry("requires_tools", List.of("exec", "web_fetch")).containsEntry("triggers", List.of("deploy", "发布"))
                .containsEntry("long", "folded text");
        assertThat(p.body()).isEqualTo("# Body");
        assertThatThrownBy(() -> Frontmatter.parse("no frontmatter")).isInstanceOf(SkillException.class);
        assertThatThrownBy(() -> Frontmatter.parse("---\nname: x\n")).isInstanceOf(SkillException.class);
    }

    @Test
    void sourcesPriorityShadowingAndErrors() throws Exception {
        Path ws = tmp.resolve("ws");
        Path home = tmp.resolve("home");
        skill(ws.resolve(".coloop/skills"), "deploy", "workspace deploy");
        skill(home.resolve("skills"), "deploy", "personal deploy");
        skill(home.resolve("skills"), "notes", "personal notes");
        skill(home.resolve("skills/learned"), "learned-one", "learned");
        Path bad = home.resolve("skills/broken");
        Files.createDirectories(bad);
        Files.writeString(bad.resolve("SKILL.md"), "---\nname: Bad Name\ndescription: x\n---\nbody");
        SkillService reg = new SkillService(ws, home).scan(null);
        assertThat(reg.get("deploy").getSource()).isEqualTo("workspace");
        assertThat(reg.get("deploy").getDescription()).isEqualTo("workspace deploy");
        assertThat(reg.getShadowed()).extracting(s -> s.getSource()).containsExactly("personal");
        assertThat(reg.get("learned-one").getSource()).isEqualTo("learned");
        assertThat(reg.get("write-skill").getSource()).isEqualTo("builtin");
        assertThat(reg.get("notes")).isNotNull();
        assertThat(reg.getErrors()).hasSize(1);
        assertThat(reg.getErrors().getFirst()).contains("invalid skill name");
    }

    @Test
    void requiresToolsHidesUnavailableAndIndexBlock() throws Exception {
        Path home = tmp.resolve("home");
        skill(home.resolve("skills"), "web-research", "research online", "Step 1.", "requires_tools: [web_search]\n");
        skill(home.resolve("skills"), "commit-msg", "write commit messages");
        SkillService reg = new SkillService(null, home).scan(Set.of("exec", "skill_view"));
        assertThat(reg.get("web-research").isAvailable()).isFalse();
        assertThat(reg.get("web-research").getMissingTools()).containsExactly("web_search");
        assertThat(reg.indexBlock()).contains("- commit-msg: write commit messages").doesNotContain("web-research")
                .contains("skill_view(name) FIRST");
    }

    // ---------------------------------------------------------------- tools
    static ToolContext ctx(SkillService reg, boolean untrusted) {
        return ToolContext.builder().runId("r").sessionId("s")
                .services(ToolServices.builder().service(SkillService.class, reg).untrusted(untrusted).build()).build();
    }

    @SuppressWarnings("unchecked")
    static String call(Tool<?> tool, ToolContext ctx, Object args) throws Exception {
        return ((Tool<Object>) tool).call(ctx, args);
    }

    static Tool<?> readTool(String name) {
        return SkillTools.readTools().stream().filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    static SkillTools.ViewArgs view(String name, String file) {
        SkillTools.ViewArgs a = new SkillTools.ViewArgs();
        a.setName(name);
        a.setFile(file);
        return a;
    }

    static SkillTools.ManageArgs manage(String action, String name, String content, String old, String replacement) {
        SkillTools.ManageArgs a = new SkillTools.ManageArgs();
        a.setAction(action);
        a.setName(name);
        a.setContent(content);
        a.setOld(old);
        a.setReplacement(replacement);
        return a;
    }

    @Test
    void skillViewBodyFilesAndTraversal() throws Exception {
        Path home = tmp.resolve("home");
        Path d = skill(home.resolve("skills"), "deploy", "does things", "Run scripts/go.sh", "");
        Files.createDirectories(d.resolve("scripts"));
        Files.writeString(d.resolve("scripts/go.sh"), "echo deploy");
        Files.writeString(home.resolve("secret.txt"), "nope");
        SkillService reg = new SkillService(null, home).scan(null);
        ToolContext c = ctx(reg, false);
        Tool<?> v = readTool("skill_view");
        assertThat(call(v, c, view("deploy", null))).contains("Run scripts/go.sh").contains("- scripts/go.sh")
                .contains(d.toString());
        assertThat(call(v, c, view("deploy", "scripts/go.sh"))).isEqualTo("echo deploy");
        assertThat(call(v, c, view("deploy", "../../secret.txt"))).contains("outside");
        assertThat(call(v, c, view("nope", null))).contains("unknown skill");
        assertThat(call(v, c, view("write-skill", null))).contains("SKILL.md");
        assertThat(call(readTool("skill_list"), c, new SkillTools.ListArgs())).contains("deploy [personal]")
                .contains("write-skill [builtin]");
    }

    @Test
    void skillManageCreatePatchDeleteWithHistory() throws Exception {
        SkillService reg = new SkillService(null, tmp.resolve("home")).scan(null);
        ToolContext c = ctx(reg, false);
        Tool<?> m = SkillTools.manageTool();
        assertThat(call(m, c, manage("create", "weekly-report", SKILL_TEXT, "", ""))).startsWith("created");
        assertThat(reg.get("weekly-report").getSource()).isEqualTo("learned");
        assertThat(call(m, c, manage("create", "weekly-report", SKILL_TEXT, "", ""))).contains("exists");
        assertThat(call(m, c, manage("patch", "weekly-report", "", "Collect", "Gather"))).startsWith("patched");
        assertThat(reg.get("weekly-report").body()).contains("Gather done items");
        Path hist = reg.learnedDir().resolve(".history/weekly-report");
        assertThat(Files.list(hist).count()).isEqualTo(1);
        assertThat(call(m, c, manage("delete", "weekly-report", "", "", ""))).startsWith("deleted");
        assertThat(reg.get("weekly-report")).isNull();
        assertThat(Files.list(hist).count()).isEqualTo(2);
    }

    @Test
    void skillManageValidationAndUntrustedRefusal() throws Exception {
        SkillService reg = new SkillService(null, tmp.resolve("home")).scan(null);
        Tool<?> m = SkillTools.manageTool();
        ToolContext c = ctx(reg, false);
        assertThat(call(m, c, manage("create", "Bad!", SKILL_TEXT, "", ""))).contains("invalid skill name");
        assertThat(call(m, c, manage("create", "other", SKILL_TEXT, "", ""))).contains("must equal");
        assertThat(call(m, c, manage("create", "x", "just text", "", ""))).contains("frontmatter");
        assertThat(call(m, ctx(reg, true), manage("create", "weekly-report", SKILL_TEXT, "", ""))).contains("refused");
        assertThat(call(m, c, manage("patch", "write-skill", "", "a", "b"))).contains("only learned skills");
    }

    @Test
    void newSkillVisibleInNextSessionAndViewable() throws Exception {
        Path home = tmp.resolve("home");
        SkillService skills = new SkillService(tmp, home);
        ToolRegistry reg = new ToolRegistry();
        SkillTools.readTools().forEach(reg::register);
        FakeProvider fake = FakeProvider.of(List.of("hi"),
                List.of(new LlmEvent.ToolCall("c1", "skill_view", Map.of("name", "commit-msg"))), List.of("done"));
        ModelRouter router = new ModelRouter(Map.entry("fake:m", fake), List.of(), 2, 0);
        AgentLoop loop = new AgentLoop(router, reg, tmp, new ColoopConfig(), null,
                new ApprovalService(null, 5, List.of(), null), null, skills);
        Loops.run(loop, RunContext.builder().sessionId("s1").workspace(tmp).build(), "hi");
        assertThat(String.valueOf(fake.getCalls().get(0).getMessages().getFirst().get("content"))).doesNotContain("commit-msg");
        skill(home.resolve("skills"), "commit-msg", "write commit messages in team format", "Prefix with [coloop].", "");
        List<RunEvent> evs = Loops.run(loop, RunContext.builder().sessionId("s2").workspace(tmp).build(), "写提交信息");
        assertThat(String.valueOf(fake.getCalls().get(1).getMessages().getFirst().get("content")))
                .contains("- commit-msg: write commit messages in team format");
        RunEvent.ToolFinished tf = Loops.last(evs, RunEvent.ToolFinished.class);
        assertThat(tf.ok()).isTrue();
        assertThat(tf.resultPreview()).contains("Prefix with [coloop].");
    }
}
