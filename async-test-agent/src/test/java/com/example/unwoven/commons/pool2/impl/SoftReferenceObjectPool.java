package com.example.unwoven.commons.pool2.impl;

import java.util.ArrayDeque;

/**
 * Stands in for commons-pool2's {@code SoftReferenceObjectPool} (#2121), which lends and takes
 * back in {@code synchronized} methods. Outside {@code com.example.agentfixture}, so the monitor
 * is not woven and only the {@code borrowObject} and {@code returnObject} call sites explain a
 * hand-off.
 *
 * @param <T> the pooled type
 */
public class SoftReferenceObjectPool<T> {

    private final ArrayDeque<T> idle = new ArrayDeque<>();

    /** @param object an idle object for the pool to lend */
    public synchronized void addObject(T object) {
        idle.addLast(object);
    }

    /** @return an idle object, or {@code null} when every object is out on loan */
    public synchronized T borrowObject() {
        return idle.pollFirst();
    }

    /** @param object an object this pool lent, given back */
    public synchronized void returnObject(T object) {
        idle.addFirst(object);
    }
}
