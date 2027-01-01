package com.coloop.plugin;

import java.util.ArrayList;
import java.util.List;

import lombok.Data;

/** 插件的基本信息及其注册的内容。 */
@Data
public class PluginInfo {
    private String name;
    /** 来源：classpath | personal | workspace */
    private String source;
    private String path = "";
    private String version = "";
    private String description = "";
    private boolean loaded;
    private String error = "";
    private List<String> tools = new ArrayList<>();
    private List<String> providers = new ArrayList<>();
    private List<String> channels = new ArrayList<>();
    private List<String> hooks = new ArrayList<>();

    public PluginInfo(String name, String source, String path) {
        this.name = name;
        this.source = source;
        this.path = path;
    }
}
