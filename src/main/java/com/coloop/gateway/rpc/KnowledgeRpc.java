package com.coloop.gateway.rpc;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.coloop.agent.service.AgentLoop;
import com.coloop.gateway.protocol.ProtocolException;
import com.coloop.memory.model.MemoryEntry;
import com.coloop.memory.model.MemorySearchResult;
import com.coloop.memory.service.MemoryService;
import com.coloop.skill.model.Skill;
import com.coloop.skill.service.SkillService;
import com.coloop.gateway.service.GatewayService;

import lombok.RequiredArgsConstructor;

/** 知识类 RPC：skills.list, skills.view, memory.list, memory.search. */
@RequiredArgsConstructor
public class KnowledgeRpc implements RpcHandler {
    private final AgentLoop loop;

    @Override
    public Set<String> methods() {
        return Set.of("skills.list", "skills.view", "memory.list", "memory.search");
    }

    @Override
    public Object handle(String method, Map<String, Object> p, GatewayService.ClientInfo client) {
        SkillService skills = loop.getSkills();
        MemoryService memory = loop.getMemory();
        switch (method) {
            case "skills.list" -> {
                if (skills == null) {
                    return Map.of("skills", List.of(), "enabled", false);
                }
                skills.scan(new HashSet<>(loop.getRegistry().names()));
                List<Map<String, Object>> rows = new ArrayList<>();
                for (Skill s : skills.getSkills().values()) {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("name", s.getName());
                    r.put("description", s.getDescription());
                    r.put("source", s.getSource());
                    r.put("available", s.isAvailable());
                    r.put("missingTools", s.getMissingTools());
                    r.put("path", String.valueOf(s.getPath()));
                    rows.add(r);
                }
                return Map.of("enabled", true, "skills", rows, "errors", skills.getErrors());
            }
            case "skills.view" -> {
                Skill s = skills != null ? skills.get(RpcHandler.str(p.get("name"))) : null;
                if (s == null) {
                    throw new ProtocolException("not_found", "unknown skill");
                }
                return Map.of("name", s.getName(), "body", s.body(), "files", s.files(), "source", s.getSource());
            }
            case "memory.list" -> {
                if (memory == null) {
                    return Map.of("enabled", false);
                }
                List<Map<String, Object>> entries = new ArrayList<>();
                for (String t : List.of("user", "memory")) {
                    for (MemoryEntry e : memory.entries(t)) {
                        Map<String, Object> r = new LinkedHashMap<>();
                        r.put("target", t);
                        r.put("content", e.getContent());
                        r.put("origin", e.getOrigin());
                        r.put("importance", e.getImportance());
                        r.put("created", e.getCreated() == null ? null : e.getCreated().toString());
                        entries.add(r);
                    }
                }
                return Map.of("enabled", true, "root", memory.getRoot().toString(), "stats", memory.stats(),
                        "entries", entries);
            }
            case "memory.search" -> {
                if (memory == null) {
                    return Map.of("results", List.of());
                }
                List<Map<String, Object>> rs = new ArrayList<>();
                for (MemorySearchResult r : memory.search(RpcHandler.str(p.get("query")), RpcHandler.intOr(p.get("k"), 10),
                        true, null)) {
                    rs.add(Map.of("content", r.entry().getContent(), "origin", r.entry().getOrigin(),
                            "file", r.entry().getPath().getFileName().toString(), "score", Math.round(r.score() * 1000) / 1000.0));
                }
                return Map.of("results", rs);
            }
            default -> throw new IllegalStateException(method);
        }
    }
}
