package com.example.unwoven;

import com.example.unwoven.commons.pool2.impl.GenericObjectPool;

/** Borrows on a pool's behalf, as a metrics library's helper does, from a class the agent does not weave (#2217). */
public final class PoolTimer {

    private PoolTimer() {
    }

    /**
     * @param <T>  the pooled type
     * @param pool the pool to borrow from
     * @return what the pool lent
     */
    public static <T> T borrow(GenericObjectPool<T> pool) {
        return pool.borrowObject(java.time.Duration.ofMillis(5));
    }
}
