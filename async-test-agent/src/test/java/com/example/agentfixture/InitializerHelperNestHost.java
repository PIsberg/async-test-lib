package com.example.agentfixture;

import java.util.HashMap;
import java.util.Map;

/**
 * A nest host: since Java 11 its nested class may call its private methods directly, from code
 * the analysis of this class never reads, so none of them is spared (#1616).
 */
public final class InitializerHelperNestHost {

    private static final Map<String, Integer> BY_NAME = new HashMap<>();

    static {
        put("one", 1);
    }

    private InitializerHelperNestHost() {
    }

    private static void put(String name, int value) {
        BY_NAME.put(name, value);
    }

    /** Calls the host's private helper at run time. */
    public static final class Caller {

        private Caller() {
        }

        public static void putAtRunTime() {
            put("two", 2);
        }
    }
}
