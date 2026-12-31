package com.coloop.security;

/** Presents an approval request to a human and blocks for the answer (allow_once / allow_session / deny). */
@FunctionalInterface
public interface ApprovalHandler {
    String ask(ApprovalRequest request) throws Exception;
}
