package com.example.agentfixture;

import java.util.Map;

/**
 * The check-then-act on a map key that {@code perturb = true} treats as a window (#2072): a
 * {@code get} and, when it found nothing, a {@code put} of the same key. Two callers that both see
 * the key absent both build a value. Here rather than in the test so both calls are woven.
 */
public final class MapCheckThenAct {

    private MapCheckThenAct() {
    }

    /** {@return the value under {@code key}, building and storing one when there is none} */
    public static Object getOrBuild(Map<String, Object> map, String key) {
        Object value = map.get(key);
        if (value == null) {
            value = new Object();
            map.put(key, value);
        }
        return value;
    }
}
