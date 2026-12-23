package com.example.unwoven;

import com.example.unwoven.commons.pool2.impl.GenericObjectPool;

/**
 * A pool subclass whose {@code borrowObject()} hands every caller the same object without the
 * pool's lock (#2121 review): it overrides the method, so a call typed by it is no hand-off, and
 * writes through what it lends race.
 *
 * @param <T> the pooled type
 */
public class SharingPool<T> extends GenericObjectPool<T> {

    private volatile T shared;

    @Override
    public void addObject(T object) {
        shared = object;
    }

    @Override
    public T borrowObject() {
        return shared;
    }
}
