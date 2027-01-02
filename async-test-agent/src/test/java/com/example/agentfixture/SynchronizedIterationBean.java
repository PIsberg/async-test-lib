package com.example.agentfixture;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

/**
 * Iterates collections it is handed, recording nothing. Woven with {@code collections=true}, the
 * for-each loops' {@code iterator()} calls reach the iteration hook; the collections themselves are
 * built by the caller, in code the agent does not weave, so the run never sees where they came from.
 */
public class SynchronizedIterationBean {

    /**
     * Iterates {@code collection} holding no lock.
     *
     * @param collection what to iterate
     * @return how many elements it had
     */
    public int iterate(Collection<?> collection) {
        int count = 0;
        for (Object ignored : collection) {
            count++;
        }
        return count;
    }

    /**
     * Iterates {@code collection} inside {@code synchronized (lock)}.
     *
     * @param lock       the monitor to hold
     * @param collection what to iterate
     * @return how many elements it had
     */
    public int iterateHolding(Object lock, Collection<?> collection) {
        synchronized (lock) {
            return iterate(collection);
        }
    }

    /**
     * Walks the entries of {@code map}, and copies it, holding no lock.
     *
     * @param map the map to read
     * @return how many entries the walk and the copy had
     */
    public int walkAndCopy(Map<?, ?> map) {
        int count = 0;
        for (Map.Entry<?, ?> ignored : map.entrySet()) {
            count++;
        }
        return count + new HashMap<>(map).size();
    }

    /**
     * Walks the entries and the keys of {@code map}, and copies it, inside {@code synchronized (lock)}.
     *
     * @param lock the monitor to hold
     * @param map  the map to read
     * @return how many entries the walks and the copy had
     */
    public int walkAndCopyHolding(Object lock, Map<?, ?> map) {
        synchronized (lock) {
            return walkAndCopy(map) + iterate(map.keySet());
        }
    }
}
