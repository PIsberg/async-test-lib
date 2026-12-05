package com.example.agentfixture;

import java.util.HashMap;
import java.util.Map;

/**
 * FreeMarker's {@code BuiltIn.BUILT_INS_BY_NAME} shape (#1616): a plain {@code HashMap} filled
 * through a helper the static initializer calls, and only read afterwards.
 */
public final class ClinitTableHolder {

    private static final Map<String, Integer> BY_NAME = new HashMap<>();

    static {
        put("one", 1);
        put("two", 2);
    }

    private ClinitTableHolder() {
    }

    private static void put(String name, int value) {
        BY_NAME.put(name, value);
    }

    public static Integer lookup(String name) {
        return BY_NAME.get(name);
    }
}
