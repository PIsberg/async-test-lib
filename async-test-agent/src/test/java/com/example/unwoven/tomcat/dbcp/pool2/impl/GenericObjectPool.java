package com.example.unwoven.tomcat.dbcp.pool2.impl;

import java.util.concurrent.LinkedBlockingDeque;

/**
 * Stands in for Tomcat's repackaged copy of commons-pool2's {@code GenericObjectPool},
 * {@code org.apache.tomcat.dbcp.pool2.impl.GenericObjectPool} (#2140): the same code under a name with
 * no {@code commons} segment, which the weaver recognises by its {@code pool2/impl} tail. Idle
 * objects wait in a {@code LinkedBlockingDeque}; the real pool uses its own repackaged copy of that
 * deque, lock-ordered the same way, so in both a return reaches the next borrower through a lock.
 *
 * <p>Outside {@code com.example.agentfixture} on purpose: the agent test weaves only that package,
 * so the deque calls in here are never seen, and only the woven {@code borrowObject} and
 * {@code returnObject} call sites in the bean can explain a hand-off.
 *
 * @param <T> the pooled type
 */
public class GenericObjectPool<T> {

    private final LinkedBlockingDeque<T> idle = new LinkedBlockingDeque<>();

    /** @param object an idle object for the pool to lend */
    public void addObject(T object) {
        idle.offerLast(object);
    }

    /** @return an idle object, or {@code null} when every object is out on loan */
    public T borrowObject() {
        return idle.pollFirst();
    }

    /**
     * @param maxWait how long a real pool would wait for an idle object; this one does not wait
     * @return an idle object, or {@code null} when every object is out on loan
     */
    public T borrowObject(java.time.Duration maxWait) {
        return idle.pollFirst();
    }

    /**
     * @param maxWaitMillis how long a real pool would wait, in milliseconds; this one does not wait
     * @return an idle object, or {@code null} when every object is out on loan
     */
    public T borrowObject(long maxWaitMillis) {
        return idle.pollFirst();
    }

    /** @param object an object this pool lent, given back */
    public void returnObject(T object) {
        idle.offerFirst(object);
    }
}
