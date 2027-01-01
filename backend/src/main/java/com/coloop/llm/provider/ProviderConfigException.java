package com.coloop.llm.provider;

/** 无法构建 provider（名称未知、缺少 key 或 URL）。 */
public class ProviderConfigException extends IllegalArgumentException {
    public ProviderConfigException(String message) {
        super(message);
    }
}
