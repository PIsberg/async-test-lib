package com.example.unwoven.commons.pool2;

/**
 * Stands in for the callbacks of commons-pool2's {@code PooledObjectFactory} that
 * {@code borrowObject} calls on the borrowing thread (#2208), with {@code BasePooledObjectFactory}'s
 * defaults, which are library code the agent does not weave.
 *
 * @param <T> the pooled type
 */
public interface PooledObjectFactory<T> {

    /** @param pooled the object about to be lent */
    default void activateObject(PooledObject<T> pooled) {
    }

    /**
     * @param pooled the object about to be lent
     * @return whether it may be lent
     */
    default boolean validateObject(PooledObject<T> pooled) {
        return true;
    }
}
