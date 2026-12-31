package com.coloop.common;

/** The request exceeds the model's context window. */
public class ContextOverflowException extends ColoopException {
    public ContextOverflowException(String message) {
        super(message);
    }
}
