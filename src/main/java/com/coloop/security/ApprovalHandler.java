package com.coloop.security;

/** 向人工展示审批请求并阻塞等待回答（allow_once / allow_session / deny）。 */
@FunctionalInterface
public interface ApprovalHandler {
    String ask(ApprovalRequest request) throws Exception;
}
