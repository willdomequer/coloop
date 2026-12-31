package com.coloop.common;

import lombok.Getter;

/** Transient failure (rate limit, 5xx, network): safe to retry or fall back to another provider. */
@Getter
public class RetryableException extends ColoopException {
    private final Integer statusCode;

    public RetryableException(String message) {
        this(message, null);
    }

    public RetryableException(String message, Integer statusCode) {
        super(message);
        this.statusCode = statusCode;
    }
}
