package com.example.agentfixture;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * A cache whose value is built inside {@link ConcurrentMap#computeIfAbsent}, the way Pebble's
 * template cache builds a parsed template (#1755): the thread that builds a value fills its list,
 * and every thread that gets the value from the map reads that list. The map publishes the value,
 * so every reader sees the list complete. The broken twin keeps adding to the list after the
 * value was published, which is a race on the list.
 */
public final class ComputedValueCache {

    /** A value with a list filled while it is built. */
    public static final class Value {
        /** Sized past every add of a run: a race on a list that grows can throw before it is reported. */
        private final List<String> parts = new ArrayList<>(1024);
    }

    private final ConcurrentMap<Integer, Value> values = new ConcurrentHashMap<>();

    private static Value build(Integer key) {
        Value value = new Value();
        for (int i = 0; i < 5; i++) {
            value.parts.add(key + "-" + i);
        }
        return value;
    }

    /**
     * {@return the total length of the parts of the value for {@code key}, building it once}
     *
     * @param key the key
     */
    public int read(int key) {
        Value value = values.computeIfAbsent(key, ComputedValueCache::build);
        int length = 0;
        for (int i = 0; i < value.parts.size(); i++) {
            length += value.parts.get(i).length();
        }
        return length;
    }

    /**
     * The broken twin: the same, then adds to the shared list with no lock.
     *
     * @param key the key
     * @return the list's size after the add
     */
    public int readAndAdd(int key) {
        Value value = values.computeIfAbsent(key, ComputedValueCache::build);
        value.parts.add("more");
        return value.parts.size();
    }
}
