package com.example.agentfixture;

import java.util.HashMap;
import java.util.Map;

/**
 * {@link ClinitTableHolder}'s twin: the same plain {@code HashMap}, filled during the run by every
 * worker with no lock, which must still be reported (#1616).
 */
public final class RunTableHolder {

    private static final Map<String, Integer> BY_NAME = new HashMap<>();

    private RunTableHolder() {
    }

    public static void put(String name, int value) {
        BY_NAME.put(name, value);
    }

    public static Integer lookup(String name) {
        return BY_NAME.get(name);
    }
}
