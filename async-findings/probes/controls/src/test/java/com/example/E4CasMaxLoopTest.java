package com.example;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

class E4CasMaxLoopTest {
    private AtomicReference<Duration> max;

    @BeforeEach
    void setUp() {
        max = new AtomicReference<>(Duration.ZERO);
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void casRetryMaximum() {
        Duration w = Duration.ofNanos(ThreadLocalRandom.current().nextLong(1_000_000L));
        Duration current;
        do {
            current = max.get();
            if (current.compareTo(w) >= 0) {
                break;
            }
        } while (!max.compareAndSet(current, w));
    }
}
