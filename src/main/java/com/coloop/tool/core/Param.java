package com.coloop.tool.core;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Describes a tool-argument field for the JSON schema sent to the model (and for validation). */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.FIELD)
public @interface Param {
    String value() default "";

    boolean required() default false;

    /** allowed string values (rendered as a JSON-schema enum) */
    String[] allowed() default {};

    long min() default Long.MIN_VALUE;

    long max() default Long.MAX_VALUE;
}
