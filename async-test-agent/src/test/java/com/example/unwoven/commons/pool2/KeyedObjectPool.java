package com.example.unwoven.commons.pool2;

/**
 * Stands in for commons-pool2's {@code KeyedObjectPool} interface (#2121).
 *
 * @param <K> the key type
 * @param <T> the pooled type
 */
public interface KeyedObjectPool<K, T> {

    /**
     * @param key the key to borrow under
     * @return an idle object, or {@code null} when every object under the key is out on loan
     */
    T borrowObject(K key);

    /**
     * @param key    the key it was borrowed under
     * @param object an object this pool lent, given back
     */
    void returnObject(K key, T object);
}
