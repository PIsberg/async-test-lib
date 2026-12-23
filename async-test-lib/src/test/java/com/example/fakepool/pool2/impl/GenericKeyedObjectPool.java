package com.example.fakepool.pool2.impl;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Keeps one queue of objects per key, each with a table of its own, as commons-pool2's keyed pool does. */
public final class GenericKeyedObjectPool {

    private final Map<String, ObjectDeque> poolMap = new ConcurrentHashMap<>();

    /**
     * @param key    the key the object belongs to
     * @param object an object this pool owns from now on
     * @param state  where the pool says it is
     */
    public void put(String key, Object object, Pooled.State state) {
        poolMap.computeIfAbsent(key, k -> new ObjectDeque()).allObjects
                .put(System.identityHashCode(object), new Pooled(object, state));
    }

    private static final class ObjectDeque {
        private final Map<Integer, Pooled> allObjects = new ConcurrentHashMap<>();
    }
}
