package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Invariant: with no refill inside the run, tokens consumed == capacity and none remain. */
class Bucket4jConsumeProbeTest {
    private Bucket bucket;
    private final AtomicInteger consumed = new AtomicInteger();

    @BeforeEach
    void setUp() {
        bucket = Bucket.builder()
                .addLimit(Bandwidth.builder().capacity(500).refillIntervally(500, Duration.ofHours(1)).build())
                .build();
    }

    @AfterEach
    void tearDown() {
        assertEquals(500, consumed.get(), "tokens consumed in one period");
        assertEquals(0, bucket.getAvailableTokens(), "tokens left");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void consumesExactlyTheCapacity() {
        int n = 1 + ThreadLocalRandom.current().nextInt(3);
        if (bucket.tryConsume(n)) {
            consumed.addAndGet(n);
        }
        if (bucket.tryConsume(1)) {
            consumed.incrementAndGet();
        }
    }
}
