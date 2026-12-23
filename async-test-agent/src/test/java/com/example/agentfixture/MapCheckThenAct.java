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

    /**
     * {@return the value under {@code key}: a {@code get}, and on a miss a value built and offered
     * with {@code putIfAbsent}, the winner kept} A caller that reaches {@code putIfAbsent} after
     * another's built a value for nothing, as Micronaut's {@code RefreshScope.getOrCreate} built 16
     * beans for 16 threads (#2008). {@code between} runs after the miss.
     */
    public static Object getBuildOrLose(Map<String, Object> map, String key, Runnable between) {
        Object value = map.get(key);
        if (value == null) {
            Object mine = new Object();
            between.run();
            Object won = map.putIfAbsent(key, mine);
            value = won == null ? mine : won;
        }
        return value;
    }

    /**
     * {@return the value under {@code key}, building and storing one with {@code replace} over a
     * placeholder when the one there is the placeholder} The get-then-replace window (#2095).
     */
    public static Object getOrReplace(Map<String, Object> map, String key, Object placeholder) {
        Object value = map.get(key);
        if (value == placeholder) {
            value = new Object();
            map.replace(key, value);
        }
        return value;
    }

    /**
     * Loads {@code key} on a miss and puts the value back; {@code between} runs after the miss, where
     * another caller's {@link #invalidate} leaves a stale value behind (#1945).
     */
    public static void loadAndPutBack(Map<String, Object> map, String key, Runnable between) {
        if (map.get(key) == null) {
            Object loaded = new Object();
            between.run();
            map.put(key, loaded);
        }
    }

    /** {@link #loadAndPutBack}, reading the key again before it loads: nothing stale goes in (#1945). */
    public static void lookAgainAndPut(Map<String, Object> map, String key, Runnable between) {
        if (map.get(key) == null) {
            between.run();
            if (map.get(key) == null) {
                map.put(key, new Object());
            }
        }
    }

    /** Drops {@code key}, or everything when {@code all} is set, because the data behind it changed. */
    public static void invalidate(Map<String, Object> map, String key, boolean all) {
        if (all) {
            map.clear();
        } else {
            map.remove(key);
        }
    }

    /** {@return the value under {@code key}, built once however many callers race}: the fix */
    public static Object buildOnce(Map<String, Object> map, String key) {
        return map.computeIfAbsent(key, k -> new Object());
    }
}
