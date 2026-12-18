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

    /** Run on the returning thread inside {@link #returnObject}, as a factory's passivateObject is (#2141 review). */
    private volatile java.util.function.Consumer<T> passivate = object -> { };

    /** @param passivate what the pool does to an object handed back, before it is idle again */
    public void onReturn(java.util.function.Consumer<T> passivate) {
        this.passivate = passivate;
    }

    /** Run on the borrowing thread, called straight from {@link #borrowObject(Object)} (#2208). */
    private volatile com.example.unwoven.commons.pool2.KeyedPooledObjectFactory<K, T> factory = (key, pooled) -> { };

    /** @param factory whose activateObject the pool calls for an object it is about to lend */
    public void activateWith(com.example.unwoven.commons.pool2.KeyedPooledObjectFactory<K, T> factory) {
        this.factory = factory;
    }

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
        T object = idle(key).pollFirst();
        if (object != null) {
            factory.activateObject(key, () -> object);
        }
        return object;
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
        passivateObject(key, object);
        idle(key).offerFirst(object);
    }

    /** Named as a keyed factory's callback is, the frame the library looks for right above returnObject. */
    private void passivateObject(K key, T object) {
        passivate.accept(object);
    }
}
