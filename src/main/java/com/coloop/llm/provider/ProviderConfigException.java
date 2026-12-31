package com.coloop.llm.provider;

/** A provider cannot be built (unknown name, missing key or URL). */
public class ProviderConfigException extends IllegalArgumentException {
    public ProviderConfigException(String message) {
        super(message);
    }
}
