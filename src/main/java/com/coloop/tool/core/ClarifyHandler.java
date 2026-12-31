package com.coloop.tool.core;

import java.util.List;

/** Asks the user a question and blocks for the answer; null = nobody answered. */
@FunctionalInterface
public interface ClarifyHandler {
    String ask(String question, List<String> options);
}
