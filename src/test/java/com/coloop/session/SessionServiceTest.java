package com.coloop.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.coloop.TestContext;
import com.coloop.audit.service.AuditService;
import com.coloop.session.model.SearchHit;
import com.coloop.session.service.SessionService;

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
}
