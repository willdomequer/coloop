package com.coloop.llm.model;

/** provider 提供的一个模型（来自其 /models 端点或内置目录）。 */
public record ModelInfo(String id, String description, Integer contextLength) {
}
