package com.coloop.gateway.protocol;

import lombok.Getter;

/** 由方法处理器抛出；转换为 {@code {"ok": false, "error": {code, message}}}. */
@Getter
public class ProtocolException extends RuntimeException {
    private final String code;

    public ProtocolException(String code, String message) {
        super(message);
        this.code = code;
    }
}
