package se.deversity.asynctest;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.platform.testkit.engine.EngineTestKit;
import org.junit.platform.testkit.engine.Event;
import org.junit.platform.testkit.engine.Events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

/**
 * A rendezvous that a peer cannot reach fails the round promptly and says why.
 *
 * <p>The hand-rolled barrier this replaces left peers waiting for the whole round timeout when one
 * worker threw before reaching it, and then reported a timeout that hid the exception that caused
 * it. Here a worker that throws breaks the round's rendezvous, so its peers fail at once and the
 * original exception stays in the report; a worker that never arrives fails its peers when the
 * rendezvous timeout passes, with a message naming the rendezvous.
 */
@E2E
class RendezvousFailureE2eTest {

    /** Rounds of the interrupt-after-meeting run: the race needs a near-simultaneous arrival. */
    private static final int ROUNDS = 3_000;

    @Test
    void aPeerThatThrowsReleasesTheOthersAtOnce() {
        long start = System.nanoTime();
        Events events = run(ThrowingPeerDummy.class);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertEquals(1, events.failed().count(), "the round must fail");
        String failure = failureText(events);
        assertTrue(failure.contains("peer failed before the rendezvous"),
                "the peer that threw must be reported as the original failure: " + failure);
        assertTrue(failure.contains("rendezvous was broken"),
                "the waiting workers must say the rendezvous broke, not that they timed out: " + failure);
        // The round timeout is 60 s; without the break every peer would wait for all of it.
        assertTrue(elapsedMs < 30_000, "peers waited " + elapsedMs + " ms instead of failing at once");
    }

    @Test
    void aPeerThatNeverArrivesFailsTheOthersAtTheRendezvousTimeout() {
        Events events = run(AbsentPeerDummy.class);

        assertEquals(1, events.failed().count(), "the round must fail");
        String failure = failureText(events);
        assertTrue(failure.contains("rendezvous"), "the failure must name the rendezvous: " + failure);
        assertTrue(failure.contains("of 3 workers"),
                "the failure must say how many workers the rendezvous waited for: " + failure);
    }

    /**
     * A worker that throws after a rendezvous it completed must not fail the peers that rendezvous
     * released: breaking it ends only meetings still waiting. On PR #2070's Gradle (21) run a peer
     * released from the rendezvous had not yet returned from its park when the thrower broke it, read
     * the terminated phase and failed "the rendezvous was broken" in a round that should have passed
     * ({@code injectInterrupts}, where a body passing the interrupt on by throwing breaks it).
     */
    @Test
    void aPeerThatThrowsAfterTheRendezvousDoesNotBreakTheOneItReleased() {
        for (int run = 0; run < 30; run++) {
            AtomicInteger role = new AtomicInteger();
            Throwable failure = null;
            try {
                AsyncTestRunner.run(AsyncTestConfig.builder().threads(2).invocations(1).useVirtualThreads(false)
                        .timeoutMs(60_000).licenseMockMode(true).build(), () -> {
                    if (role.getAndIncrement() == 0) {
                        long until = System.nanoTime() + 20_000_000L; // the peer parks at the rendezvous first
                        while (System.nanoTime() < until) {
                            Thread.onSpinWait();
                        }
                        AsyncTestContext.rendezvous();
                        throw new IllegalStateException("thrown after the rendezvous");
                    }
                    AsyncTestContext.rendezvous();
                });
            } catch (Throwable t) { // NOPMD - the run is expected to fail; what it reports is the test
                failure = t;
            }
            assertTrue(failure != null, "the worker that threw must fail run " + run);
            StringWriter text = new StringWriter();
            failure.printStackTrace(new PrintWriter(text));
            assertTrue(text.toString().contains("thrown after the rendezvous"), text.toString());
            assertFalse(text.toString().contains("rendezvous was broken"),
                    "run " + run + ": a peer the rendezvous had released was failed by the break: " + text);
        }
    }

    /**
     * A worker that a peer interrupts right after a rendezvous they both completed must not fail as
     * cancelled: the meeting happened, and the interrupt is for the body. {@code Phaser} checks the
     * phase before the interrupt flag, so a waiter interrupted in between threw
     * {@code InterruptedException} for a meeting that had completed, and the round failed
     * "Interrupted while waiting at the rendezvous; the round was cancelled" (#2204, seen on PR #2203's
     * Ignite regression leg, where the canceller interrupts the task it just met).
     */
    @Test
    void aPeerInterruptedJustAfterACompletedRendezvousIsNotCancelled() throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        Map<Integer, Thread> tasks = new ConcurrentHashMap<>();
        AsyncTestRunner.run(AsyncTestConfig.builder().threads(2).invocations(ROUNDS).useVirtualThreads(false)
                .timeoutMs(120_000).licenseMockMode(true).failOn(FailOn.NONE).build(), () -> {
            int body = bodies.getAndIncrement();
            int round = body / 2;
            if (body % 2 == 0) {
                tasks.put(round, Thread.currentThread());
                AsyncTestContext.rendezvous();
                long deadline = System.nanoTime() + 30_000_000_000L;
                while (!Thread.currentThread().isInterrupted()) {
                    if (System.nanoTime() > deadline) {
                        throw new AssertionError("the task was never interrupted in round " + round);
                    }
                    Thread.onSpinWait();
                }
                Thread.interrupted();
                tasks.remove(round);
            } else {
                AsyncTestContext.rendezvous();
                tasks.get(round).interrupt();
            }
        });
    }

    /**
     * The other direction of #2204: a worker interrupted while its peer has not arrived still fails
     * the round as cancelled. The peer interrupts it once it is parked at the rendezvous and never
     * arrives, so the phase cannot have moved and the interrupt is no meeting's.
     */
    @Test
    void aWorkerInterruptedBeforeItsPeerArrivesFailsTheRoundAsCancelled() {
        AtomicInteger role = new AtomicInteger();
        AtomicReference<Thread> waiter = new AtomicReference<>();
        Throwable failure = null;
        try {
            AsyncTestRunner.run(AsyncTestConfig.builder().threads(2).invocations(1).useVirtualThreads(false)
                    .timeoutMs(60_000).licenseMockMode(true).failOn(FailOn.NONE).build(), () -> {
                if (role.getAndIncrement() == 0) {
                    waiter.set(Thread.currentThread());
                    AsyncTestContext.rendezvous();
                    return;
                }
                long deadline = System.nanoTime() + 30_000_000_000L;
                Thread first = waiter.get();
                while (first == null || first.getState() != Thread.State.TIMED_WAITING) {
                    if (System.nanoTime() > deadline) {
                        throw new AssertionError("the first worker never parked at the rendezvous");
                    }
                    Thread.onSpinWait();
                    first = waiter.get();
                }
                first.interrupt();
            });
        } catch (Throwable t) { // NOPMD - the run is expected to fail; what it reports is the test
            failure = t;
        }
        assertTrue(failure != null, "a worker interrupted before its peer arrived must fail the round");
        StringWriter text = new StringWriter();
        failure.printStackTrace(new PrintWriter(text));
        assertTrue(text.toString().contains("Interrupted while waiting at the rendezvous; the round was cancelled"),
                text.toString());
    }

    private static Events run(Class<?> dummy) {
        return EngineTestKit.engine("junit-jupiter").selectors(selectClass(dummy)).execute().testEvents();
    }

    private static String failureText(Events events) {
        Event failed = events.failed().list().get(0);
        Throwable cause = failed.getPayload(org.junit.platform.engine.TestExecutionResult.class)
                .flatMap(org.junit.platform.engine.TestExecutionResult::getThrowable).orElseThrow();
        StringBuilder text = new StringBuilder(String.valueOf(cause));
        for (Throwable s : cause.getSuppressed()) {
            text.append(" | ").append(s);
        }
        return text.toString();
    }

    static class ThrowingPeerDummy {
        private final AtomicInteger role = new AtomicInteger();

        @AsyncTest(threads = 3, invocations = 1, timeoutMs = 60_000, useVirtualThreads = false, detectAll = true)
        void oneWorkerThrowsBeforeTheRendezvous() {
            if (role.getAndIncrement() == 0) {
                throw new IllegalStateException("peer failed before the rendezvous");
            }
            AsyncTestContext.rendezvous();
        }
    }

    static class AbsentPeerDummy {
        private final AtomicInteger role = new AtomicInteger();

        @AsyncTest(threads = 3, invocations = 1, timeoutMs = 60_000, useVirtualThreads = false, detectAll = true)
        void oneWorkerSkipsTheRendezvous() {
            if (role.getAndIncrement() == 0) {
                return;
            }
            AsyncTestContext.rendezvous(Duration.ofMillis(300));
        }
    }
}
