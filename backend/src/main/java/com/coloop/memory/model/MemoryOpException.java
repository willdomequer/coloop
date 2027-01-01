package com.coloop.memory.model;

/** 记忆操作被拒绝（达到上限、匹配不唯一、目标无效）。 */
public class MemoryOpException extends IllegalArgumentException {
    public MemoryOpException(String message) {
        super(message);
    }
}
