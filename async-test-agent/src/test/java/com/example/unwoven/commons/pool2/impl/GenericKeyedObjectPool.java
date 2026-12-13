package com.example.unwoven.commons.pool2.impl;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingDeque;

/**
 * Stands in for commons-pool2's {@code GenericKeyedObjectPool} (#2121): one
 * {@code LinkedBlockingDeque} of idle objects per key, as in the real pool. Outside
 * {@code com.example.agentfixture} for the reason {@link GenericObjectPool} is.
 *
 * @param <K> the key type
 * @param <T> the pooled type
 */
public class GenericKeyedObjectPool<K, T> implements com.example.unwoven.commons.pool2.KeyedObjectPool<K, T> {

    private final Map<K, LinkedBlockingDeque<T>> idle = new ConcurrentHashMap<>();

    private LinkedBlockingDeque<T> idle(K key) {
        return idle.computeIfAbsent(key, k -> new LinkedBlockingDeque<>());
    }

    /**
     * @param key    the key to lend it under
     * @param object an idle object for the pool to lend
     */
    public void addObject(K key, T object) {
        idle(key).offerLast(object);
    }

    /**
     * @param key the key to borrow under
     * @return an idle object, or {@code null} when every object under the key is out on loan
     */
    public T borrowObject(K key) {
        return idle(key).pollFirst();
    }

    /**
     * @param key     the key to borrow under
     * @param maxWait how long a real pool would wait; this one does not wait
     * @return an idle object, or {@code null}
     */
    public T borrowObject(K key, java.time.Duration maxWait) {
        return idle(key).pollFirst();
    }

    /**
     * @param key           the key to borrow under
     * @param maxWaitMillis how long a real pool would wait, in milliseconds; this one does not wait
     * @return an idle object, or {@code null}
     */
    public T borrowObject(K key, long maxWaitMillis) {
        return idle(key).pollFirst();
    }

    /**
     * @param key    the key it was borrowed under
     * @param object an object this pool lent, given back
     */
    public void returnObject(K key, T object) {
        idle(key).offerFirst(object);
    }
}
