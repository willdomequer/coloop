package com.coloop.common;

/** agent 运行时的基础异常。 */
public class ColoopException extends RuntimeException {
    public ColoopException(String message) {
        super(message);
    }

    public ColoopException(String message, Throwable cause) {
        super(message, cause);
    }
}
