package com.example.unwoven;

import com.example.unwoven.commons.pool2.impl.GenericObjectPool;

/**
 * As {@link DelegatingPool}, but overriding the timed form, the one commons-pool2's other two forms end
 * in and so the one a library's instrumented pool overrides (#2209 review).
 *
 * @param <T> the pooled type
 */
public class TimedDelegatingPool<T> extends GenericObjectPool<T> {

    @Override
    public T borrowObject(java.time.Duration maxWait) {
        return super.borrowObject(maxWait);
    }
}
