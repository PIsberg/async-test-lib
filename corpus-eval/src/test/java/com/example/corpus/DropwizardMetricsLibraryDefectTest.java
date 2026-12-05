package com.example.corpus;

import com.codahale.metrics.ExponentiallyDecayingReservoir;
import com.codahale.metrics.Histogram;
import com.codahale.metrics.MetricRegistry;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.corpus.LibraryDefectRuns.causeChain;
import static com.example.corpus.LibraryDefectRuns.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Two Dropwizard Metrics 4.2.40 defects, each found by the probe's invariant under
 * {@code @AsyncTest} and each with a twin that serializes the calls:
 *
 * <ul>
 *   <li>{@code ExponentiallyDecayingReservoir} holds more samples than its bound
 *       (async-findings report 08, #1875);</li>
 *   <li>{@code MetricRegistry.counter(name)} racing {@code remove(name)} throws a false
 *       "already used for a different type of metric" (report 22, #1883).</li>
 * </ul>
 */
class DropwizardMetricsLibraryDefectTest {

    private static final int BOUND = 4;

    /**
     * The overshoot happens while the reservoir is still filling (report 08), so every round
     * gets a fresh one: the six workers of a round draw consecutive body numbers and share it.
     */
    private static void reservoir(boolean locked) throws Throwable {
        Map<Integer, Histogram> perRound = new ConcurrentHashMap<>();
        AtomicInteger bodies = new AtomicInteger();
        AsyncTestRunner.run(config(6, locked ? 50 : 300).build(), () -> {
            int body = bodies.getAndIncrement();
            Histogram histogram = perRound.computeIfAbsent(body / 6,
                    r -> new Histogram(new ExponentiallyDecayingReservoir(BOUND, 0.015)));
            for (int i = 0; i < 2; i++) {
                if (locked) {
                    synchronized (histogram) {
                        histogram.update(body);
                    }
                } else {
                    histogram.update(body);
                }
            }
            AsyncTestContext.rendezvous(); // every worker of the round has updated
            int size = histogram.getSnapshot().size();
            assertTrue(size <= BOUND, "reservoir holds " + size + " samples, bound is " + BOUND);
        });
    }

    @Test
    void reservoirOutgrowsItsBound() {
        Throwable thrown = assertThrows(Throwable.class, () -> reservoir(false));
        assertTrue(causeChain(thrown).contains("bound is " + BOUND), causeChain(thrown));
    }

    @Test
    void serializedUpdatesStayWithinTheBound() throws Throwable {
        reservoir(true);
    }

    private static void registry(boolean locked) throws Throwable {
        MetricRegistry registry = new MetricRegistry();
        Object lock = new Object();
        AsyncTestRunner.run(config(6, locked ? 50 : 300).build(), () -> {
            // ten calls a body: one per body missed the race in 1 of 5 local runs
            for (int i = 0; i < 10; i++) {
                String name = "c" + ThreadLocalRandom.current().nextInt(4);
                boolean remove = ThreadLocalRandom.current().nextInt(3) == 0;
                if (locked) {
                    synchronized (lock) {
                        counterOrRemove(registry, name, remove);
                    }
                } else {
                    counterOrRemove(registry, name, remove);
                }
            }
        });
    }

    private static void counterOrRemove(MetricRegistry registry, String name, boolean remove) {
        if (remove) {
            registry.remove(name);
        } else {
            registry.counter(name).inc();
        }
    }

    @Test
    void counterRacingRemoveThrowsAFalseTypeError() {
        Throwable thrown = assertThrows(Throwable.class, () -> registry(false));
        assertTrue(causeChain(thrown).contains("already used for a different type of metric"), causeChain(thrown));
    }

    @Test
    void serializedCounterAndRemoveNeverThrow() throws Throwable {
        registry(true);
    }
}
