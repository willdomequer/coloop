package com.coloop.gateway.protocol;

import lombok.Getter;

/** Raised by method handlers; becomes {@code {"ok": false, "error": {code, message}}}. */
@Getter
public class ProtocolException extends RuntimeException {
    private final String code;

    public ProtocolException(String code, String message) {
        super(message);
        this.code = code;
    }
}
