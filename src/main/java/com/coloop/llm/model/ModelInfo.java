package com.coloop.llm.model;

/** A model offered by a provider (from its /models endpoint or the built-in catalogue). */
public record ModelInfo(String id, String description, Integer contextLength) {
}
