package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.netty.util.concurrent.DefaultPromise;
import io.netty.util.concurrent.ImmediateEventExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

class NettyPromiseRaceProbeTest {
    private DefaultPromise<Integer> promise;
    private final AtomicInteger wins = new AtomicInteger();
    private final AtomicInteger added = new AtomicInteger();
    private final AtomicInteger notified = new AtomicInteger();

    @BeforeEach
    void setUp() {
        promise = new DefaultPromise<>(ImmediateEventExecutor.INSTANCE);
    }

    @AfterEach
    void tearDown() {
        assertEquals(1, wins.get(), "more than one trySuccess won the race");
        assertEquals(added.get(), notified.get(), "a listener was lost or called twice");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void addListenerRacesCompletion() {
        promise.addListener(f -> notified.incrementAndGet());
        added.incrementAndGet();
        if (promise.trySuccess(1)) {
            wins.incrementAndGet();
        }
    }
}
