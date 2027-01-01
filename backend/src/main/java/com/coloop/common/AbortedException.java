package com.coloop.common;

/** 运行被用户或系统取消。 */
public class AbortedException extends ColoopException {
    public AbortedException() {
        super("aborted");
    }
}
