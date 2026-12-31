package com.coloop.tool.core;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonProperty;

/** JSON schema for tool-argument classes (String, numbers, booleans, lists, nested classes), plus validation. */
public final class Schemas {
    private Schemas() {
    }

    public static Map<String, Object> of(Class<?> type) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        Map<String, Object> props = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();
        Object defaults = instantiate(type);
        for (Field f : fields(type)) {
            String name = jsonName(f);
            Map<String, Object> p = typeSchema(f.getGenericType());
            Param param = f.getAnnotation(Param.class);
            if (param != null) {
                if (!param.value().isEmpty()) {
                    p.put("description", param.value());
                }
                if (param.allowed().length > 0) {
                    p.put("enum", List.of(param.allowed()));
                }
                if (param.min() != Long.MIN_VALUE) {
                    p.put("minimum", param.min());
                }
                if (param.max() != Long.MAX_VALUE) {
                    p.put("maximum", param.max());
                }
                if (param.required()) {
                    required.add(name);
                }
            }
            Object def = defaultOf(f, defaults);
            if (def != null && !(def instanceof List<?> l && l.isEmpty())) {
                p.put("default", def);
            }
            props.put(name, p);
        }
        schema.put("properties", props);
        if (!required.isEmpty()) {
            schema.put("required", required);
        }
        return schema;
    }

    static List<Field> fields(Class<?> type) {
        return Arrays.stream(type.getDeclaredFields())
                .filter(f -> !Modifier.isStatic(f.getModifiers()) && !f.isSynthetic()).toList();
    }

    static String jsonName(Field f) {
        JsonProperty jp = f.getAnnotation(JsonProperty.class);
        return jp != null && !jp.value().isEmpty() ? jp.value() : f.getName();
    }

    private static Object instantiate(Class<?> type) {
        try {
            var c = type.getDeclaredConstructor();
            c.setAccessible(true);
            return c.newInstance();
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static Object defaultOf(Field f, Object instance) {
        if (instance == null) {
            return null;
        }
        try {
            f.setAccessible(true);
            Object v = f.get(instance);
            return v instanceof String || v instanceof Number || v instanceof Boolean || v instanceof List ? v : null;
        } catch (IllegalAccessException e) {
            return null;
        }
    }

    private static Map<String, Object> typeSchema(Type t) {
        Map<String, Object> p = new LinkedHashMap<>();
        if (t instanceof ParameterizedType pt && pt.getRawType() == List.class) {
            p.put("type", "array");
            p.put("items", typeSchema(pt.getActualTypeArguments()[0]));
            return p;
        }
        Class<?> c = (Class<?>) t;
        if (c == String.class) {
            p.put("type", "string");
        } else if (c == int.class || c == Integer.class || c == long.class || c == Long.class) {
            p.put("type", "integer");
        } else if (c == double.class || c == Double.class || c == float.class) {
            p.put("type", "number");
        } else if (c == boolean.class || c == Boolean.class) {
            p.put("type", "boolean");
        } else if (Map.class.isAssignableFrom(c)) {
            p.put("type", "object");
        } else {
            return of(c);
        }
        return p;
    }

    /** Required fields present, enums respected, numeric bounds held. Returns an error message or null. */
    public static String validate(Object args) {
        for (Field f : fields(args.getClass())) {
            Param param = f.getAnnotation(Param.class);
            if (param == null) {
                continue;
            }
            Object v;
            try {
                f.setAccessible(true);
                v = f.get(args);
            } catch (IllegalAccessException e) {
                continue;
            }
            String name = jsonName(f);
            if (param.required() && (v == null || (v instanceof String s && s.isEmpty() && false))) {
                return name + ": field required";
            }
            if (v instanceof String s && param.allowed().length > 0 && !Arrays.asList(param.allowed()).contains(s)) {
                return name + ": must be one of " + String.join(", ", param.allowed());
            }
            if (v instanceof Number n) {
                if (n.longValue() < param.min()) {
                    return name + ": must be >= " + param.min();
                }
                if (n.longValue() > param.max()) {
                    return name + ": must be <= " + param.max();
                }
            }
            if (v instanceof List<?> list && param.max() != Long.MAX_VALUE && list.size() > param.max()) {
                return name + ": at most " + param.max() + " items";
            }
            if (v instanceof List<?> list && param.min() != Long.MIN_VALUE && list.size() < param.min()) {
                return name + ": at least " + param.min() + " items";
            }
        }
        return null;
    }
}
