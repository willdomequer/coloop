package com.coloop.app;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.coloop.agent.service.AgentLoop;
import com.coloop.audit.service.AuditService;
import com.coloop.common.ColoopHome;
import com.coloop.config.ColoopConfig;
import com.coloop.cron.service.CronService;
import com.coloop.cron.tool.CronTools;
import com.coloop.llm.provider.ModelRouter;
import com.coloop.llm.provider.Provider;
import com.coloop.llm.provider.ProviderFactory;
import com.coloop.memory.service.MemoryService;
import com.coloop.memory.tool.MemoryTools;
import com.coloop.plugin.PluginService;
import com.coloop.security.ApprovalHandler;
import com.coloop.security.ApprovalService;
import com.coloop.session.service.SessionService;
import com.coloop.session.tool.SessionSearchTool;
import com.coloop.skill.service.SkillService;
import com.coloop.skill.tool.SkillTools;
import com.coloop.subagent.DelegateTaskTool;
import com.coloop.subagent.SubagentService;
import com.coloop.tool.builtin.AgentTools;
import com.coloop.tool.builtin.FileTools;
import com.coloop.tool.builtin.ShellTool;
import com.coloop.tool.builtin.WebFetchTool;
import com.coloop.tool.core.ToolRegistry;

import lombok.Builder;
import lombok.Getter;

/** Assembles an agent loop from configuration: model router, tools, approvals, memory, skills, plugins. */
@Getter
public final class AgentRuntime {
    private final AgentLoop loop;
    private final PluginService plugins;

    private AgentRuntime(AgentLoop loop, PluginService plugins) {
        this.loop = loop;
        this.plugins = plugins;
    }

    @Builder
    public static AgentRuntime build(ColoopConfig config, Path workspace, String model, SessionService sessions,
                                     AuditService audit, CronService cron, ApprovalHandler approvalHandler,
                                     java.util.function.Function<String, Provider> providerFactory) {
        ColoopConfig cfg = config != null ? config : new ColoopConfig();
        if (model != null && !model.isBlank()) {
            cfg.getModel().setPrimary(model);
        }
        Path ws = workspace.toAbsolutePath().normalize();
        Path home = ColoopHome.ensure();
        var factory = providerFactory != null ? providerFactory : (java.util.function.Function<String, Provider>) ProviderFactory::create;
        String primary = cfg.getModel().getPrimary();
        List<Map.Entry<String, Provider>> fallback = new ArrayList<>();
        for (String f : cfg.getModel().getFallback()) {
            try {
                fallback.add(Map.entry(f, factory.apply(f)));
            } catch (RuntimeException ignored) {
                // a misconfigured fallback is skipped, the primary still works
            }
        }
        ModelRouter router = new ModelRouter(Map.entry(primary, factory.apply(primary)), fallback, 2, 0.5);

        ToolRegistry reg = new ToolRegistry();
        FileTools.all().forEach(reg::register);
        reg.register(new ShellTool());
        reg.register(new WebFetchTool());
        AgentTools.all().forEach(reg::register);
        MemoryService memory = null;
        if (cfg.getMemory().isEnabled()) {
            memory = new MemoryService(home.resolve("memory"), cfg.getMemory().getMemoryChars(), cfg.getMemory().getUserChars());
            MemoryTools.all().forEach(reg::register);
        }
        SkillService skills = null;
        if (cfg.getSkills().isEnabled()) {
            skills = new SkillService(ws, home);
            SkillTools.readTools().forEach(reg::register);
            if (cfg.getSkills().isWorkshop()) {
                reg.register(SkillTools.manageTool());
            }
        }
        if (sessions != null) {
            reg.register(new SessionSearchTool());
        }
        if (cron != null && cfg.getCron().isEnabled()) {
            CronTools.all().forEach(reg::register);
        }
        SubagentService subagents = null;
        if (cfg.getSubagents().isEnabled()) {
            var sc = cfg.getSubagents();
            subagents = new SubagentService(sc.getMaxDepth(), sc.getMaxParallel(), sc.getMaxGlobal(), sc.getMaxTurns(),
                    sc.getTimeoutS());
            reg.register(new DelegateTaskTool());
        }
        PluginService plugins = new PluginService();
        if (cfg.getPlugins().isEnabled()) {
            plugins.loadAll(reg, home, ws, cfg.getPlugins());
        }
        ApprovalService approvals = new ApprovalService(approvalHandler, cfg.getPermissions().getApprovalTimeoutS(),
                cfg.getPermissions().getAllow(), audit);
        AgentLoop loop = new AgentLoop(router, reg, ws, cfg, sessions, approvals, memory, skills);
        loop.setHooks(plugins.getHooks());
        if (audit != null) {
            loop.provide(AuditService.class, audit);
        }
        if (cron != null && cfg.getCron().isEnabled()) {
            loop.provide(CronService.class, cron);
        }
        if (subagents != null) {
            loop.provide(SubagentService.class, subagents);
        }
        return new AgentRuntime(loop, plugins);
    }
}
