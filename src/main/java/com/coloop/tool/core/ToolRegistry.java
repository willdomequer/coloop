package com.coloop.tool.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Ordered set of tools offered to the model. */
public class ToolRegistry {
    private final Map<String, Tool<?>> tools = new LinkedHashMap<>();

    public synchronized void register(Tool<?> tool) {
        String name = tool.name();
        if (tools.containsKey(name)) {
            throw new IllegalArgumentException("tool '" + name + "' is already registered");
        }
        tools.put(name, tool);
    }

    public synchronized Tool<?> remove(String name) {
        return tools.remove(name);
    }

    public synchronized Tool<?> get(String name) {
        return tools.get(name);
    }

    public synchronized List<String> names() {
        return new ArrayList<>(tools.keySet());
    }

    public synchronized List<Tool<?>> all() {
        return new ArrayList<>(tools.values());
    }

    public synchronized List<Map<String, Object>> schemas() {
        return tools.values().stream().map(t -> t.spec().jsonSchema()).toList();
    }
}
