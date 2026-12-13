package com.example.unwoven.commons.pool2;

/**
 * Stands in for commons-pool2's {@code BaseObjectPool}, the abstract base of
 * {@code SoftReferenceObjectPool} and of pools written by hand (#2121). A call typed by it, or by a
 * subclass that declares neither method, may reach any implementation.
 *
 * @param <T> the pooled type
 */
public abstract class BaseObjectPool<T> implements ObjectPool<T> {
}
