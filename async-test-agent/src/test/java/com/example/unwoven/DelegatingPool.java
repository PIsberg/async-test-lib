package com.example.unwoven;

import com.example.unwoven.commons.pool2.impl.GenericObjectPool;

/**
 * A pool subclass the agent does not weave, whose {@code borrowObject()} only passes the call on, as
 * a library's own instrumented pool does (#2209). The pool's lock still orders each hand-off.
 *
 * @param <T> the pooled type
 */
public class DelegatingPool<T> extends GenericObjectPool<T> {

    @Override
    public T borrowObject() {
        return super.borrowObject();
    }
}
