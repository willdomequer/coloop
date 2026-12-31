package com.coloop.common;

/** Base error of the agent runtime. */
public class ColoopException extends RuntimeException {
    public ColoopException(String message) {
        super(message);
    }

    public ColoopException(String message, Throwable cause) {
        super(message, cause);
    }
}
