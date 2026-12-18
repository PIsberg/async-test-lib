package com.example.fakepool.pool2.impl;

/** One object a fake pool owns and its state, read as commons-pool2's {@code DefaultPooledObject} is (#2207 review). */
public final class Pooled {

    /** The states the library tells apart, and one it must read as back. */
    public enum State { IDLE, ALLOCATED, EVICTION }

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

    /** @return where the object is */
    public State getState() {
        return state;
    }
}
