package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.smallrye.mutiny.Multi;
import io.smallrye.mutiny.subscription.MultiEmitter;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariant: a Multi emitter used from many threads delivers every item exactly once, and the subscriber's
 * onItem never runs on two threads at once (Reactive Streams rule 1.3).
 */
class MutinyEmitterProbeTest {
    private final AtomicReference<MultiEmitter<? super Integer>> emitter = new AtomicReference<>();
    private final Map<Integer, AtomicInteger> received = new ConcurrentHashMap<>();
    private final AtomicInteger inOnItem = new AtomicInteger();
    private final AtomicInteger overlaps = new AtomicInteger();
    private final AtomicInteger emitted = new AtomicInteger();

    @BeforeEach
    void setUp() {
        Multi.createFrom().<Integer>emitter(emitter::set).subscribe().with(i -> {
            if (inOnItem.incrementAndGet() > 1) overlaps.incrementAndGet();
            received.computeIfAbsent(i, k -> new AtomicInteger()).incrementAndGet();
            inOnItem.decrementAndGet();
        });
    }

    @AfterEach
    void tearDown() {
        emitter.get().complete();
        int twice = (int) received.values().stream().filter(n -> n.get() > 1).count();
        assertEquals(emitted.get(), received.size(), "items delivered");
        assertEquals(0, twice, "items delivered twice");
        assertEquals(0, overlaps.get(), "onItem ran on two threads at once");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void emit() {
        emitter.get().emit(emitted.incrementAndGet());
    }
}
