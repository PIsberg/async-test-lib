package com.example.unwoven.commons.pool2;

/**
 * {@link PooledObjectFactory} for a keyed pool (#2208).
 *
 * @param <K> the key type
 * @param <T> the pooled type
 */
public interface KeyedPooledObjectFactory<K, T> {

    /**
     * @param key    the key the object is lent under
     * @param pooled the object about to be lent
     */
    void activateObject(K key, PooledObject<T> pooled);
}
