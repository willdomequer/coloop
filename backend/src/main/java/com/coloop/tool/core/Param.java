package com.coloop.tool.core;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** 描述工具参数字段，用于发送给模型的 JSON schema（及校验）。 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.FIELD)
public @interface Param {
    String value() default "";

    boolean required() default false;

    /** 允许的字符串取值（渲染为 JSON-schema enum） */
    String[] allowed() default {};

    long min() default Long.MIN_VALUE;

    long max() default Long.MAX_VALUE;
}
