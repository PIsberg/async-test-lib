package com.example.corpus;

// caught-by #1880: EXCEPTION inc() racing clear() throws, or a later increment is missing

import io.prometheus.metrics.core.metrics.Counter;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;


import static com.example.corpus.LibraryDefectRuns.causeChain;
import static com.example.corpus.LibraryDefectRuns.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Prometheus client_java 1.10.0: {@code Counter.inc()} racing {@code clear()} throws
 * {@code NullPointerException}, or caches the removed data point so that every later increment
 * disappears (async-findings report 17, #1880).
 *
 * <p>Found by the invariant: {@code inc()} never throws. The twin serializes the two calls.
 */
class PrometheusClientLibraryDefectTest {

    private static void run(boolean locked) throws Throwable {
        Counter counter = Counter.builder().name("corpus_clear_total").build();
        Object lock = new Object();
        LibraryDefectRuns.run(config(6, locked ? 50 : LibraryDefectRuns.roundsUntilItRaces(300)).build(), () -> {
            java.util.SplittableRandom random = LibraryDefectRuns.random(); // a replay draws what the failing round drew (#1943)
            // ten calls a body: one per body missed the race in 1 of 3 runs pinned to 4 cores
            for (int i = 0; i < 10; i++) {
                boolean clear = random.nextInt(8) == 0;
                if (locked) {
                    synchronized (lock) {
                        step(counter, clear);
                    }
                } else {
                    step(counter, clear);
                }
            }
        });
        double before = counter.collect().getDataPoints().get(0).getValue();
        counter.inc();
        double after = counter.collect().getDataPoints().get(0).getValue();
        assertTrue(after == before + 1, "an inc() after the run is not visible: " + before + " then " + after);
    }

    private static void step(Counter counter, boolean clear) {
        if (clear) {
            counter.clear();
        } else {
            counter.inc();
        }
    }

    @Test
    @Tag("async-finding-1880")
    void incRacingClearThrowsOrLosesLaterIncrements() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("NullPointerException") || chain.contains("an inc() after the run"), chain);
    }

    @Test
    void serializedIncAndClearKeepCounting() throws Throwable {
        run(true);
    }
}
