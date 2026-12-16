package com.example.fakepool.pool2.impl;

/**
 * Named like commons-pool2's pool, which is all the library asks of a pool's class (whether it lends
 * as a pool) and of a stack frame (whether an access is the pool's own) (#2183).
 */
public final class GenericObjectPool {

    /** @param passivate runs inside this pool's frame, as a factory callback does */
    public static void returnObject(Runnable passivate) {
        passivate.run();
    }
}
