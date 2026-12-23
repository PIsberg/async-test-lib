package com.example.fakepool.pool2.impl;

/**
 * Named like commons-pool2's pool, which is all the library asks of a pool's class (whether it lends
 * as a pool) and of a stack frame (whether an access is the pool's own) (#2183).
 */
public final class GenericObjectPool {

    /** Named as the real pool's table is, which is where the library reads an object's state (#2207 review). */
    private final java.util.Map<Integer, Pooled> allObjects = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * @param object an object this pool owns from now on
     * @param state  where the pool says it is
     * @return the pool's wrapper of it
     */
    public Pooled put(Object object, Pooled.State state) {
        Pooled wrapper = new Pooled(object, state);
        allObjects.put(System.identityHashCode(object), wrapper);
        return wrapper;
    }

    /**
     * @param object an object this pool owns from now on, in a wrapper of the user's own
     * @param state  where the pool says it is
     */
    public void putReporting(Object object, Pooled.State state) {
        allObjects.put(System.identityHashCode(object), new Pooled.Reporting(object, state));
    }

    /** @param passivate runs inside this pool's frame, as a factory callback does */
    public static void returnObject(Runnable passivate) {
        passivate.run();
    }

    /** @param activate runs straight from this pool's borrowObject frame, as a factory's activateObject does (#2208) */
    public static void borrowObject(Runnable activate) {
        activate.run();
    }

    /** @param activate runs straight from this pool's evict frame, as the evictor's activateObject does (#2208) */
    public static void evict(Runnable activate) {
        activate.run();
    }

    private static final ThreadLocal<Runnable> PASSIVATE = new ThreadLocal<>();

    /** @param passivate what the next {@link #returnObject()} on this thread runs as its factory callback */
    public static void onReturn(Runnable passivate) {
        PASSIVATE.set(passivate);
    }

    /**
     * Runs the callback {@link #onReturn} set through a {@code passivateObject} frame, as commons-pool2
     * calls its factory. Takes no argument, so a caller's call comes right after the hook's, as a
     * woven call site's does (#2141).
     */
    public static void returnObject() {
        passivateObject();
    }

    private static void passivateObject() {
        Runnable passivate = PASSIVATE.get();
        if (passivate != null) {
            passivate.run();
        }
    }
}
