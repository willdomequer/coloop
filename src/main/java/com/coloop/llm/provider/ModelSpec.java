package com.coloop.llm.provider;

/** {@code "openai:gpt-4o"} → provider {@code openai}, model {@code gpt-4o}; no prefix → default provider. */
public record ModelSpec(String provider, String model) {
    public static final String DEFAULT_PROVIDER = "openai";

    public static ModelSpec parse(String spec) {
        int i = spec.indexOf(':');
        if (i < 0) {
            return new ModelSpec(DEFAULT_PROVIDER, spec);
        }
        String p = spec.substring(0, i).trim().toLowerCase();
        return new ModelSpec(p.isEmpty() ? DEFAULT_PROVIDER : p, spec.substring(i + 1));
    }

    /** {@code hy4-flash} → same provider as {@code current}; {@code openai:gpt-4o} stays as given. */
    public static String resolve(String arg, String current) {
        String a = arg.trim();
        return a.contains(":") ? a : parse(current).provider() + ":" + a;
    }
}
