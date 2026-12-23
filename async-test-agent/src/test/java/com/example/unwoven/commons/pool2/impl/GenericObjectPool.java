package com.example.unwoven.commons.pool2.impl;

import java.util.concurrent.LinkedBlockingDeque;

/**
 * Stands in for commons-pool2's {@code GenericObjectPool}, which the weaver recognises by the tail
 * of its name as shaded copies keep it (#1983). Idle objects wait in a {@code LinkedBlockingDeque},
 * as in the real pool, so a return reaches the next borrower through the deque's lock.
 *
 * <p>Outside {@code com.example.agentfixture} on purpose: the agent test weaves only that package,
 * so the deque calls in here are never seen, and only the woven {@code borrowObject} and
 * {@code returnObject} call sites in the bean can explain a hand-off.
 *
 * @param <T> the pooled type
 */
public class GenericObjectPool<T> implements com.example.unwoven.commons.pool2.TrackedPool<T> {

    private final LinkedBlockingDeque<T> idle = new LinkedBlockingDeque<>();

    /** Where each object is, under the real pool's name for it: the library asks it before it reports (#2207 review). */
    private final java.util.Map<T, Pooled<T>> allObjects =
            java.util.Collections.synchronizedMap(new java.util.IdentityHashMap<>());

    /**
     * One object of the pool and its state.
     *
     * @param <T> the pooled type
     */
    public static final class Pooled<T> {
        private final T object;
        private volatile String state = "IDLE";

        Pooled(T object) {
            this.object = object;
        }

        /** @return the object the pool owns */
        public T getObject() {
            return object;
        }

        /** @return {@code IDLE} or {@code ALLOCATED} */
        public String getState() {
            return state;
        }
    }

    /** Loans made, as the real pool counts them (#2217 review). */
    private final java.util.concurrent.atomic.AtomicLong borrowed = new java.util.concurrent.atomic.AtomicLong();

    /** @return how many objects this pool has lent since it was made */
    public final long getBorrowedCount() {
        return borrowed.get();
    }

    private T lend() {
        T object = idle.pollFirst();
        if (object != null) {
            borrowed.incrementAndGet();
            allObjects.computeIfAbsent(object, Pooled::new).state = "ALLOCATED";
        }
        return object;
    }

    /** Run on the returning thread inside {@link #returnObject}, as a factory's passivateObject is (#2183). */
    private volatile java.util.function.Consumer<T> passivate = object -> { };

    /** Run on the returning thread after the object is idle again, as a keyed pool's reuseCapacity runs (#2141 review). */
    private volatile java.util.function.Consumer<T> afterIdle = object -> { };

    /** @param afterIdle what the pool does on the returning thread once the object is idle again */
    public void onIdle(java.util.function.Consumer<T> afterIdle) {
        this.afterIdle = afterIdle;
    }

    /** @param passivate what the pool does to an object handed back, before it is idle again */
    public void onReturn(java.util.function.Consumer<T> passivate) {
        this.passivate = passivate;
    }

    /** Run on the borrowing thread, called straight from {@link #borrowObject()}, as the real pool does (#2208). */
    private volatile com.example.unwoven.commons.pool2.PooledObjectFactory<T> factory =
            new com.example.unwoven.commons.pool2.PooledObjectFactory<>() { };

    /** @param factory whose activateObject and validateObject the pool calls for an object it is about to lend */
    public void activateWith(com.example.unwoven.commons.pool2.PooledObjectFactory<T> factory) {
        this.factory = factory;
    }

    /** @param object an idle object for the pool to lend */
    public void addObject(T object) {
        allObjects.put(object, new Pooled<>(object));
        idle.offerLast(object);
    }

    /** @return an idle object, or {@code null} when every object is out on loan */
    public T borrowObject() {
        T object = lend();
        if (object != null) {
            factory.activateObject(() -> object);
            if (!factory.validateObject(() -> object)) {
                return null;
            }
        }
        return object;
    }

    /**
     * @param maxWait how long a real pool would wait for an idle object; this one does not wait
     * @return an idle object, or {@code null} when every object is out on loan
     */
    public T borrowObject(java.time.Duration maxWait) {
        return lend();
    }

    /**
     * @param maxWaitMillis how long a real pool would wait, in milliseconds; this one does not wait
     * @return an idle object, or {@code null} when every object is out on loan
     */
    public T borrowObject(long maxWaitMillis) {
        return lend();
    }

    /** @param object an object this pool lent, given back */
    public void returnObject(T object) {
        passivateObject(object);
        allObjects.computeIfAbsent(object, Pooled::new).state = "IDLE";
        idle.offerFirst(object);
        reuseCapacity(object);
    }

    /** Named as the real pool's step after the offer is: already outside the hand-off (#2141 review). */
    private void reuseCapacity(T object) {
        afterIdle.accept(object);
    }

    /** Named as a factory's callback is, the frame the library looks for right above returnObject (#2141). */
    private void passivateObject(T object) {
        passivate.accept(object);
    }
}
