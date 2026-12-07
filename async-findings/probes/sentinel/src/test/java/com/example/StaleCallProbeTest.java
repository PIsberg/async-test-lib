package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.alibaba.csp.sentinel.AsyncEntry;
import com.alibaba.csp.sentinel.slots.block.degrade.circuitbreaker.CircuitBreaker.State;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * Two threads share one exception-count breaker (opens after more than 2 errors, 1 s window). Thread A makes a slow
 * call while the breaker is closed. Thread B's calls fail, the breaker opens, and after the window B is admitted as the
 * half-open probe. A's call then returns successfully, before the probe ends. The probe should decide: the breaker
 * stays HALF_OPEN with no other call admitted, and goes back to OPEN when the probe fails.
 */
class StaleCallProbeTest {
    static final AtomicInteger round = new AtomicInteger();
    static final AtomicInteger role = new AtomicInteger();
    static volatile String resource;
    static volatile CountDownLatch slowEntered;
    static volatile CountDownLatch probeInFlight;
    static volatile CountDownLatch slowReturned;
    static final LongAdder rounds = new LongAdder();
    static final LongAdder wrong = new LongAdder();
    static final Queue<String> seen = new ConcurrentLinkedQueue<>();

    @BeforeEachInvocation
    void freshBreaker() {
        resource = "payments-" + round.incrementAndGet();
        Breakers.rule(resource, 2, 1);
        role.set(0);
        slowEntered = new CountDownLatch(1);
        probeInFlight = new CountDownLatch(1);
        slowReturned = new CountDownLatch(1);
    }

    @AsyncTest(threads = 2, invocations = 10, timeoutMs = 300_000, useVirtualThreads = false)
    void slowCallAndProbe() throws InterruptedException {
        String r = resource;
        if (role.getAndIncrement() == 0) {
            AsyncEntry slow = Breakers.enter(r); // admitted while CLOSED
            slowEntered.countDown();
            probeInFlight.await();
            Breakers.succeed(slow); // returns late, successfully
            slowReturned.countDown();
        } else {
            slowEntered.await();
            for (int i = 0; i < 3; i++) {
                Breakers.fail(Breakers.enter(r));
            }
            Thread.sleep(1200); // past the 1 s window
            AsyncEntry probe = Breakers.enter(r); // the half-open probe
            probeInFlight.countDown();
            slowReturned.await();
            State afterSlowCall = Breakers.state(r);
            AsyncEntry other = Breakers.enter(r);
            if (other != null) Breakers.succeed(other);
            if (probe != null) Breakers.fail(probe);
            State afterProbe = Breakers.state(r);
            rounds.increment();
            String outcome = "probe admitted=" + (probe != null) + " after the earlier call=" + afterSlowCall
                    + " another call admitted=" + (other != null) + " after the probe failed=" + afterProbe;
            seen.add(outcome);
            if (probe == null || afterSlowCall != State.HALF_OPEN || other != null || afterProbe != State.OPEN) {
                wrong.increment();
            }
        }
    }

    @AfterAll
    static void verify() {
        System.out.println("RESULT rounds=" + rounds.sum() + " where the earlier call decided=" + wrong.sum()
                + " first: " + seen.peek());
        assertEquals(0, wrong.sum(), "rounds where a call admitted before the breaker opened decided the half-open state");
    }
}
