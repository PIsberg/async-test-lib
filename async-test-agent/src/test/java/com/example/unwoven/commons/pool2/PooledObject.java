package com.example.unwoven.commons.pool2;

/**
 * Stands in for commons-pool2's {@code PooledObject}, the wrapper a pool hands its factory's
 * callbacks (#2208).
 *
 * @param <T> the pooled type
 */
@FunctionalInterface
public interface PooledObject<T> {

    /** @return the object the pool lends */
    T getObject();
}
