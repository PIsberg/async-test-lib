package com.example.regressions.faulttolerance;

// caught-by #2019: INVARIANT

import io.smallrye.faulttolerance.api.CircuitBreakerState;
import io.smallrye.faulttolerance.api.Guard;
import org.eclipse.microprofile.faulttolerance.exceptions.CircuitBreakerOpenException;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.example.regressions.faulttolerance.Runs.causeChain;
import static com.example.regressions.faulttolerance.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SmallRye Fault Tolerance 7.1.1, standalone {@code Guard}: a circuit breaker's {@code onStateChange}
 * observer is told the states in an order the breaker cannot take, such as OPEN twice in a row
 * (async-findings report 143, defect 2, #2019). {@code CircuitBreaker.toOpen}, {@code toHalfOpen} and
 * {@code toClosed} fire the event after their compare-and-set, on whichever thread won it, so two
 * transitions made close together can be announced in the reverse order: the timer thread wins OPEN
 * to HALF_OPEN, a worker probes, fails and wins HALF_OPEN to OPEN and fires, and then the timer fires.
 * The report saw 12,628 of 273,000 arrivals out of order.
 *
 * <p>Each round has a breaker of its own (request volume 2, failure ratio 1, success threshold 1,
 * as in the report) and an observer that compares each state it is told with the one before: the
 * breaker only moves CLOSED to OPEN, OPEN to HALF_OPEN, and HALF_OPEN to OPEN or CLOSED. Eight
 * workers call it with a failing action for 40 ms. With delay 0, as in the report, transitions follow
 * each other at once, and every arrival must still be legal; this allows 300 rounds, and the runner
 * stops at the first failing round. The twin is the same workload with a 500 ms delay, longer than
 * the workers call, so no two transitions overlap: its observer must be told OPEN, then HALF_OPEN, and
 * nothing else.
 */
class CircuitBreakerObserverTest {

    private static final int THREADS = 8;
    private static final long CALLING_NANOS = 40_000_000L;

    private static final class Episode {
        final String name;
        final AtomicReference<CircuitBreakerState> last = new AtomicReference<>(CircuitBreakerState.CLOSED);
        final Queue<CircuitBreakerState> arrivals = new ConcurrentLinkedQueue<>();
        final AtomicReference<String> firstImpossible = new AtomicReference<>();
        final AtomicInteger impossible = new AtomicInteger();
        final Guard guard;

        Episode(String name, long delayMs) {
            this.name = name;
            guard = Guard.create().withCircuitBreaker().name(name).requestVolumeThreshold(2).failureRatio(1.0)
                    .delay(delayMs, ChronoUnit.MILLIS).successThreshold(1).onStateChange(this::told).done().build();
        }

        private void told(CircuitBreakerState state) {
            CircuitBreakerState before = last.getAndSet(state);
            arrivals.add(state);
            boolean possible = switch (before) {
                case CLOSED -> state == CircuitBreakerState.OPEN;
                case OPEN -> state == CircuitBreakerState.HALF_OPEN;
                case HALF_OPEN -> state != CircuitBreakerState.HALF_OPEN;
            };
            if (!possible) {
                impossible.incrementAndGet();
                firstImpossible.compareAndSet(null, state + " after " + before);
            }
        }

        void callUntil(long end) {
            while (System.nanoTime() < end) {
                try {
                    guard.call(() -> {
                        throw new IllegalStateException("down");
                    }, Integer.class);
                } catch (IllegalStateException | CircuitBreakerOpenException expected) {
                    // the action fails, or the breaker refuses the call
                } catch (Exception other) {
                    throw new AssertionError("a call through breaker " + name + " threw " + other, other);
                }
            }
        }

        void everyArrivalWasPossible(int round) {
            if (impossible.get() > 0) {
                throw new AssertionError("in round " + round + " the breaker's observer was told " + firstImpossible.get()
                        + ", an order the breaker cannot take (" + impossible.get() + " of " + arrivals.size()
                        + " arrivals)");
            }
        }
    }

    private static void run(String prefix, long delayMs, int rounds) throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        Map<Integer, Episode> episodes = new ConcurrentHashMap<>();
        AsyncTestRunner.run(config(THREADS, rounds).build(), () -> {
            int body = bodies.getAndIncrement();
            int round = body / THREADS;
            Episode episode = episodes.computeIfAbsent(round, r -> new Episode(prefix + "-" + r, delayMs));
            AsyncTestContext.rendezvous(); // every worker has the round's breaker
            episode.callUntil(System.nanoTime() + CALLING_NANOS);
            AsyncTestContext.rendezvous(); // nobody calls the breaker any more
            if (body % THREADS == 0) {
                try {
                    if (delayMs == 0) {
                        Thread.sleep(50); // a notification still on its way
                        episode.everyArrivalWasPossible(round);
                    } else {
                        long deadline = System.nanoTime() + 5 * delayMs * 1_000_000L;
                        while (episode.arrivals.size() < 2 && System.nanoTime() < deadline) {
                            Thread.sleep(10);
                        }
                        episode.everyArrivalWasPossible(round);
                        List<CircuitBreakerState> told = List.copyOf(episode.arrivals);
                        if (!told.equals(List.of(CircuitBreakerState.OPEN, CircuitBreakerState.HALF_OPEN))) {
                            throw new AssertionError("in round " + round + " the twin's observer was told " + told
                                    + ", not OPEN then HALF_OPEN");
                        }
                    }
                } finally {
                    episodes.remove(round);
                }
            }
        });
    }

    @Test
    void transitionsInQuickSuccessionReachTheObserverInAnImpossibleOrder() {
        Throwable thrown = assertThrows(Throwable.class, () -> run("delay-0", 0, 300));
        assertTrue(causeChain(thrown).contains("an order the breaker cannot take"), causeChain(thrown));
    }

    @Test
    void transitionsFurtherApartThanTheCallsReachTheObserverInOrder() throws Throwable {
        run("delay-500", 500, 20);
    }
}
