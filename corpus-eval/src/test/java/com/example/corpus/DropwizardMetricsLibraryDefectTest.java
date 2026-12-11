package com.example.corpus;

// caught-by #1883: EXCEPTION counter racing remove throws a false type error

import com.codahale.metrics.MetricRegistry;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;


import static com.example.corpus.LibraryDefectRuns.causeChain;
import static com.example.corpus.LibraryDefectRuns.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Dropwizard Metrics 4.2.40: {@code MetricRegistry.counter(name)} racing {@code remove(name)}
 * throws a false "already used for a different type of metric" (async-findings report 22,
 * #1883). Found by the invariant: get-or-create never throws when one type is
 * used. The twin serializes the calls.
 *
 * <p>The same library's reservoir overshoot (report 08, #1875) is not pinned
 * here. It reproduced in none of 300 fresh reservoirs on the 4-core CI runner, nor of 1000 locally
 * pinned to 4 cores, with or without the controlled schedule or cold code; the probe's 4 of 4 ran on
 * 16 cores. A bound of n overshoots only when n + 1 updates are inside one {@code put} window at once;
 * the isolated build {@code async-findings/regressions/dropwizard-metrics/} pins it with a bound of 1.
 */
class DropwizardMetricsLibraryDefectTest {

    private static void registry(boolean locked) throws Throwable {
        MetricRegistry registry = new MetricRegistry();
        Object lock = new Object();
        LibraryDefectRuns.run(config(6, locked ? 50 : 3000).build(), () -> {
            java.util.SplittableRandom random = LibraryDefectRuns.random(6); // a replay draws what the failing round drew (#1943)
            // One name for every call, 100 calls a body: the false error needs a register that
            // loses to another thread and a remove before the loser reads the name again. With
            // four names and one call a body it missed in 1 of 5 local runs, with four names and
            // ten calls once on CI (Java 26), and with one name, ten calls and 300 rounds once on
            // CI (Java 21, the 300 rounds took 0.15 s). The runner stops at the first failing
            // round, so the 3,000-round cap costs time only on a run that never races.
            for (int i = 0; i < 100; i++) {
                String name = "c";
                boolean remove = random.nextInt(3) == 0;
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
    @Tag("async-finding-1883")
    void counterRacingRemoveThrowsAFalseTypeError() {
        Throwable thrown = assertThrows(Throwable.class, () -> registry(false));
        assertTrue(causeChain(thrown).contains("already used for a different type of metric"), causeChain(thrown));
    }

    @Test
    void serializedCounterAndRemoveNeverThrow() throws Throwable {
        registry(true);
    }
}
