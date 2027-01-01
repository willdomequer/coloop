package com.coloop.skill.model;

/** SKILL.md 无效或技能操作无效。 */
public class SkillException extends IllegalArgumentException {
    public SkillException(String message) {
        super(message);
    }
}
