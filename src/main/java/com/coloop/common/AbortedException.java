package com.coloop.common;

/** The run was cancelled by the user or the system. */
public class AbortedException extends ColoopException {
    public AbortedException() {
        super("aborted");
    }
}
