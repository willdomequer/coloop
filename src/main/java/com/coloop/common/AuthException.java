package com.coloop.common;

/** Authentication / authorization failure. Never retried. */
public class AuthException extends ColoopException {
    public AuthException(String message) {
        super(message);
    }
}
