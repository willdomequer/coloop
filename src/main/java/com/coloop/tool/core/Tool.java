package com.coloop.tool.core;

/** A tool: metadata + handler. {@code A} is the argument class described by {@link ToolSpec#getArgsType()}. */
public interface Tool<A> {
    ToolSpec spec();

    String call(ToolContext ctx, A args) throws Exception;

    default String name() {
        return spec().getName();
    }
}
