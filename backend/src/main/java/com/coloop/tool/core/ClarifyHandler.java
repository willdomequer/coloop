package com.coloop.tool.core;

import java.util.List;

/** 向用户提问并阻塞等待回答；null 表示无人回答。 */
@FunctionalInterface
public interface ClarifyHandler {
    String ask(String question, List<String> options);
}
