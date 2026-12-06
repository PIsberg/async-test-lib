package com.example.regressions.metrics;

import com.codahale.metrics.ExponentiallyDecayingReservoir;
import com.codahale.metrics.Histogram;
import com.codahale.metrics.Snapshot;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.metrics.Runs.causeChain;
import static com.example.regressions.metrics.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Dropwizard Metrics 4.2.40 {@code ExponentiallyDecayingReservoir}: concurrent updates of a new
 * reservoir leave it holding more samples than its bound, and the excess stays (async-findings
 * report 08, #1875). {@code update} increments its count, then takes the unbounded {@code put}
 * branch when {@code newCount <= size || values.isEmpty()}. Every update that increments past the
 * bound before the first ones have published their {@code put} sees the map empty and puts too;
 * the other branch removes exactly one entry per insert, so the excess is never trimmed. The
 * reservoir's own {@code size()} is {@code min(size, count)} and hides it; the snapshot an
 * application reads does not.
 *
 * <p>The invariant: after the updates, the snapshot holds at most the bound. Each round builds a
 * fresh reservoir with a bound of 2, as the report's probe did with 4, and its 4 workers update it
 * once each. The workers line up by spinning on a counter after the rendezvous: the rendezvous
 * releases them microseconds apart, wider than the window (one {@code put}). The overshoot needs
 * bound + 1 workers inside the window at once, so a bound of 4 needs 5 running on a 4-core runner:
 * pinned to 4 cores with {@code taskset}, 6 workers and a bound of 4 overshot in 3 of 6 runs of
 * 1,000 rounds (at rounds 286 to 995), while 4 workers and a bound of 2 overshot in 12 of 12 runs, by
 * round 500 at the latest. The probe's 4 of 4 ran on 16 cores, with the first round on cold code.
 *
 * <p>The twin runs the same workload with each update under one lock, the fix an application can
 * make, and asserts every round holds exactly the bound and counted all 4 updates.
 */
class ReservoirBoundTest {

    private static final int THREADS = 4;
    private static final int BOUND = 2;
    private static final int ROUNDS = 10_000;

    private static final class Round {
        final Histogram histogram = new Histogram(new ExponentiallyDecayingReservoir(BOUND, 0.015));
        final AtomicInteger lined = new AtomicInteger();
    }

    private static void run(boolean locked, AtomicInteger checked) throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        Map<Integer, Round> rounds = new ConcurrentHashMap<>();
        AsyncTestRunner.run(config(THREADS, ROUNDS).build(), () -> {
            int body = bodies.getAndIncrement();
            int index = body / THREADS;
            Round round = rounds.computeIfAbsent(index, i -> new Round());
            AsyncTestContext.rendezvous();
            round.lined.incrementAndGet();
            while (round.lined.get() < THREADS) {
                Thread.onSpinWait();
            }
            if (locked) {
                synchronized (round) {
                    round.histogram.update(body);
                }
            } else {
                round.histogram.update(body);
            }
            AsyncTestContext.rendezvous(); // every update of this round has returned
            if (body % THREADS == 0) {
                rounds.remove(index);
                Snapshot snapshot = round.histogram.getSnapshot();
                if (snapshot.size() > BOUND) {
                    throw new AssertionError("reservoir holds " + snapshot.size() + " samples, bound is " + BOUND
                            + ", in round " + index + " of " + ROUNDS);
                }
                if (locked && (snapshot.size() != BOUND || round.histogram.getCount() != THREADS)) {
                    throw new AssertionError("the twin's round " + index + " holds " + snapshot.size()
                            + " samples of " + round.histogram.getCount() + " updates");
                }
                checked.incrementAndGet();
            }
        });
    }

    @Test
    void concurrentUpdatesOfANewReservoirHoldMoreSamplesThanItsBound() {
        AtomicInteger checked = new AtomicInteger();
        Throwable thrown = assertThrows(Throwable.class, () -> run(false, checked));
        String chain = causeChain(thrown);
        System.out.println("overshoot after " + checked.get() + " clean rounds: "
                + chain.lines().filter(l -> l.contains("reservoir holds")).findFirst().orElse(chain));
        assertTrue(chain.contains("samples, bound is " + BOUND + ", in round"), chain);
    }

    @Test
    void updatesUnderOneLockKeepEveryReservoirAtItsBound() throws Throwable {
        AtomicInteger checked = new AtomicInteger();
        run(true, checked);
        assertEquals(ROUNDS, checked.get());
    }
}
