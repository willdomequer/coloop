package com.coloop.skill.model;

/** Invalid SKILL.md or skill operation. */
public class SkillException extends IllegalArgumentException {
    public SkillException(String message) {
        super(message);
    }
}
