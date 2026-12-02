package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.lang3.concurrent.EventCountCircuitBreaker;
import org.apache.commons.lang3.concurrent.ThresholdCircuitBreaker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** 600 events against a threshold of 599 must open both breakers; the same 600 against 1,000,000 must never report open. */
class Lang3BreakerProbeTest {
    EventCountCircuitBreaker events;
    EventCountCircuitBreaker farEvents;
    ThresholdCircuitBreaker farThreshold;
    ThresholdCircuitBreaker threshold;
    final AtomicInteger calls = new AtomicInteger();
    final AtomicInteger earlyOpen = new AtomicInteger();

    @BeforeEach
    void setUp() {
        events = new EventCountCircuitBreaker(599, 1, TimeUnit.HOURS);
        threshold = new ThresholdCircuitBreaker(599L);
        farEvents = new EventCountCircuitBreaker(1_000_000, 1, TimeUnit.HOURS);
        farThreshold = new ThresholdCircuitBreaker(1_000_000L);
    }

    @AfterEach
    void check() {
        System.out.println("PROBE calls=" + calls + " events.open=" + events.isOpen() + " threshold.open=" + threshold.isOpen() + " thresholdSum=" + threshold.getThreshold());
        assertEquals(0, earlyOpen.get(), "breaker reported open before the threshold was crossed");
        assertTrue(events.isOpen(), "EventCountCircuitBreaker open after 600 > 599 events");
        assertTrue(threshold.isOpen(), "ThresholdCircuitBreaker open after 600 > 599");
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void body() {
        calls.incrementAndGet();
        events.incrementAndCheckState();
        threshold.incrementAndCheckState(1L);
        // 600 events against a limit of 1,000,000: a breaker reporting open here is a defect, whatever the interleaving.
        if (!farEvents.incrementAndCheckState() || !farThreshold.incrementAndCheckState(1L)) earlyOpen.incrementAndGet();
    }
}
