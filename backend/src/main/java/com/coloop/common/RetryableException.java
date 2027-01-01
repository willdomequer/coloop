package com.coloop.common;

import lombok.Getter;

/** 临时性故障（限流、5xx、网络）：可以安全重试或回退到其他 provider。 */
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
