package com.coloop.channel.core;

import java.util.function.BiFunction;

/** Channels with inline buttons (approval prompts): the router installs the callback (peer, data) → note. */
public interface ButtonCallbacks {
    void setOnCallback(BiFunction<String, String, String> callback);
}
