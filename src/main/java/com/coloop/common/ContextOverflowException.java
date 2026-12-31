package com.coloop.common;

/** 请求超出了模型的上下文窗口。 */
public class ContextOverflowException extends ColoopException {
    public ContextOverflowException(String message) {
        super(message);
    }
}
