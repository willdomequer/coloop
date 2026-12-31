package com.coloop.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.coloop.TestContext;
import com.coloop.agent.Loops;
import com.coloop.agent.event.RunEvent;
import com.coloop.agent.model.RunContext;
import com.coloop.agent.service.AgentLoop;
import com.coloop.audit.service.AuditService;
import com.coloop.config.ColoopConfig;
import com.coloop.llm.model.LlmEvent;
import com.coloop.llm.provider.FakeProvider;
import com.coloop.llm.provider.ModelRouter;
import com.coloop.security.ApprovalService;
import com.coloop.session.model.SearchHit;
import com.coloop.session.service.SessionService;
import com.coloop.session.tool.SessionSearchTool;
import com.coloop.tool.core.ToolRegistry;

class SessionServiceTest extends TestContext {
    @Autowired
    SessionService sessions;
    @Autowired
    AuditService audit;

    @Test
    void appendLoadSearchAndDelete() {
        sessions.ensureSession("s1", Path.of("/tmp/ws"), "第一个会话");
        sessions.append("s1", Map.of("role", "user", "content", "请帮我部署 coloop 网关"), "r1");
        sessions.append("s1", Map.of("role", "assistant", "content", "已经部署完毕"), "r1");
        assertThat(sessions.loadMessages("s1")).hasSize(2);
        assertThat(sessions.get("s1").getMessageCount()).isEqualTo(2);
        assertThat(sessions.find("s")).isNotNull();

        List<SearchHit> hits = sessions.search("coloop 部署", 10, null, null, null);
        assertThat(hits).hasSize(1);
        assertThat(hits.getFirst().snippet()).contains("«coloop»").contains("«部署»");
        assertThat(sessions.search("部署", 10, null, "r1", null)).isEmpty();

        sessions.startRun("r1", "s1", "fake:m", "h");
        sessions.finishRun("r1", "ok", 10, 5, 2, null);
        assertThat(sessions.usage("s1").getInputTokens()).isEqualTo(10);
        sessions.addCompaction("s1", 1, "summary", 100, 20);
        assertThat(sessions.latestCompaction("s1").getSummary()).isEqualTo("summary");

        audit.record("tool_call", "s1", "r1", "exec", "ok", null, null);
        assertThat(audit.latest(5)).hasSize(1);

        sessions.delete("s1");
        assertThat(sessions.get("s1")).isNull();
        assertThat(sessions.search("coloop", 10, null, null, null)).isEmpty();
    }

    @Test
    void loopPersistsRestoresAndSearchesPastSessions(@org.junit.jupiter.api.io.TempDir Path ws) {
        FakeProvider fake = FakeProvider.of(List.of("网关端口是 18790"),
                List.of(new LlmEvent.ToolCall("c1", "session_search", Map.of("query", "网关端口", "scope", "others"))),
                List.of("找到了"));
        ToolRegistry reg = new ToolRegistry();
        reg.register(new SessionSearchTool());
        AgentLoop loop = new AgentLoop(new ModelRouter(Map.entry("fake:m", fake), List.of(), 2, 0), reg, ws,
                new ColoopConfig(), sessions, new ApprovalService(null, 5, List.of(), null), null, null);
        RunContext a = RunContext.builder().sessionId("past-1").workspace(ws).build();
        Loops.run(loop, a, "网关端口是多少");

        RunContext restored = AgentLoop.restore(sessions, RunContext.builder().sessionId("past-1").workspace(ws).build());
        assertThat(restored.getHistory()).hasSize(2);
        assertThat(restored.getTotals().get("runs")).isEqualTo(1L);

        List<RunEvent> evs = Loops.run(loop, RunContext.builder().sessionId("now-2").workspace(ws).build(), "之前说的网关端口？");
        RunEvent.ToolFinished tf = Loops.last(evs, RunEvent.ToolFinished.class);
        assertThat(tf.resultPreview()).contains("session past-1").contains("«网关端口»是 18790");
        assertThat(tf.resultPreview()).doesNotContain("this session");
    }
}
