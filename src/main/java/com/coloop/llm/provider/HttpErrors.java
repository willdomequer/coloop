package com.coloop.llm.provider;

import com.coloop.common.AuthException;
import com.coloop.common.ContextOverflowException;
import com.coloop.common.RetryableException;

/** Maps HTTP status + body to the error taxonomy. */
final class HttpErrors {
    private HttpErrors() {
    }

    static RuntimeException of(int status, String body) {
        String text = body == null ? "" : body.substring(0, Math.min(500, body.length()));
        String low = text.toLowerCase();
        if (status == 401 || status == 403) {
            return new AuthException("authentication failed (" + status + "): " + text);
        }
        if ((status == 400 || status == 413) && (low.contains("context") || low.contains("prompt is too long")
                || low.contains("too many tokens"))) {
            return new ContextOverflowException(text);
        }
        return new RetryableException("provider error (" + status + "): " + text, status);
    }
}
