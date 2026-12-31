package com.coloop.channel.core;

import java.util.function.BiFunction;

/** 支持内联按钮（审批提示）的 channel：由 router 安装回调 (peer, data) → note。 */
public interface ButtonCallbacks {
    void setOnCallback(BiFunction<String, String, String> callback);
}
