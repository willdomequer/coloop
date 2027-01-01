package com.coloop.common;

/** 认证 / 授权失败。永不重试。 */
public class AuthException extends ColoopException {
    public AuthException(String message) {
        super(message);
    }
}
