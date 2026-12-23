package com.example.fakepool.pool2.impl;

import java.util.ArrayList;

/** Keeps its objects in a list, as commons-pool2's soft reference pool does. */
public final class SoftReferenceObjectPool {

    private final ArrayList<Pooled> allReferences = new ArrayList<>();

    /**
     * @param object an object this pool owns from now on
     * @param state  where the pool says it is
     */
    public void put(Object object, Pooled.State state) {
        allReferences.removeIf(p -> p.getObject() == object);
        allReferences.add(new Pooled(object, state));
    }
}
