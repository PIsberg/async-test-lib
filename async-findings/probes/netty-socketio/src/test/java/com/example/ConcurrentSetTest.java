package com.example;

import io.netty.util.internal.PlatformDependent;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import se.deversity.asynctest.AsyncTest;

/** Control for the report on RoomsSilentTest: a set backed by a ConcurrentHashMap, shared on purpose. Nothing is wrong here. */
class ConcurrentSetTest {
    static final Set<Integer> jdk = Collections.newSetFromMap(new ConcurrentHashMap<>());
    static final Set<Integer> netty = Collections.newSetFromMap(PlatformDependent.<Integer, Boolean>newConcurrentHashMap());

    @AsyncTest(threads = 4, invocations = 50, detectAll = true)
    void addAndRemove() {
        int me = (int) Thread.currentThread().threadId();
        for (int i = 0; i < 50; i++) {
            jdk.add(me);
            jdk.remove(me);
            netty.add(me);
            netty.remove(me);
        }
    }
}
