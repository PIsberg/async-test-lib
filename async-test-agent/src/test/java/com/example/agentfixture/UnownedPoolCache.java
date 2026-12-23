package com.example.agentfixture;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * A cache on a {@code ConcurrentHashMap}, for {@code UnownedCollectionAttributionWeavingTest}
 * (#2253): the broken one fills a miss with a get then a put, so two racing callers both build and
 * both put; the correct one builds inside {@code computeIfAbsent}.
 */
public final class UnownedPoolCache {

    private final ConcurrentMap<String, Object> entries = new ConcurrentHashMap<>();
    private final boolean broken;

    public UnownedPoolCache(boolean broken) {
        this.broken = broken;
    }

    /** {@return the entry for {@code key}, building it on a miss} */
    public Object getOrCreate(String key) {
        if (!broken) {
            return getOrCreateAtomically(key);
        }
        Object entry = entries.get(key);
        if (entry == null) {
            Thread.yield(); // the window two racing callers both pass
            entry = new Object();
            entries.put(key, entry);
        }
        return entry;
    }

    /** {@return the entry for {@code key}, built once inside {@code computeIfAbsent}} */
    private Object getOrCreateAtomically(String key) {
        return entries.computeIfAbsent(key, k -> new Object());
    }
}
