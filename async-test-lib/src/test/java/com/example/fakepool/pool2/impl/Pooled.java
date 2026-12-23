package com.example.fakepool.pool2.impl;

/** One object a fake pool owns and its state, read as commons-pool2's {@code DefaultPooledObject} is (#2207 review). */
public class Pooled {

    /** A wrapper of the user's own, with a field that only shares the name of the pool's. */
    static final class Reporting extends Pooled {
        @SuppressWarnings("unused") // read by name, which is the point
        private final String state = "IDLE";

        Reporting(Object object, State state) {
            super(object, state);
        }
    }

    /** States the library must tell apart: with the pool, out, with the evictor, and no longer the pool's. */
    public enum State { IDLE, ALLOCATED, EVICTION, INVALID }

    private final Object object;
    private final State state;

    Pooled(Object object, State state) {
        this.object = object;
        this.state = state;
    }

    /** @return the object the pool owns */
    public Object getObject() {
        return object;
    }

    /** @return where the object is; under this wrapper's monitor, which commons-pool2 2.13 holds for a whole return */
    public synchronized State getState() {
        return state;
    }
}
