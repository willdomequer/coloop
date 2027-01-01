package com.coloop.tool.core;

/** 工具：元数据 + 处理器。{@code A} 为 {@link ToolSpec#getArgsType()} 描述的参数类。 */
public interface Tool<A> {
    ToolSpec spec();

    String call(ToolContext ctx, A args) throws Exception;

    default String name() {
        return spec().getName();
    }
}
