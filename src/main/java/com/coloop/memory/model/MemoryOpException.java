package com.coloop.memory.model;

/** A memory operation was rejected (limit reached, ambiguous match, bad target). */
public class MemoryOpException extends IllegalArgumentException {
    public MemoryOpException(String message) {
        super(message);
    }
}
