package com.example.fakepool.pool2;

/** Named like the wrapper commons-pool2 hands its factory's callbacks, which is how the library knows it (#2208). */
@FunctionalInterface
public interface PooledObject {

    /** @return the object the pool lends */
    Object getObject();
}
