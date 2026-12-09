package com.example.regressions.micronaut;

// caught-by #2001: INVARIANT

import io.micronaut.context.ApplicationContext;
import io.micronaut.runtime.context.scope.refresh.RefreshEvent;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.micronaut.Runs.causeChain;
import static com.example.regressions.micronaut.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Micronaut Core 5.3.0 {@code RefreshScope.getOrCreate}: reads {@code refreshableBeans.get(id)},
 * builds the target outside any lock, then {@code putIfAbsent} and closes its own copy if it lost, so
 * every thread that first touches a {@code @Refreshable} bean at once builds a target of its own, runs
 * its {@code @PostConstruct}, and all but one then run {@code @PreDestroy} (async-findings report 137,
 * defect 2, #2001). The report saw 16 targets for 16 threads in 100 of 100 rounds; a monitor per bean
 * identifier gave 1.
 *
 * <p>Invariant: one refresh of a {@code @Refreshable} bean leads to exactly one new target, however
 * many threads call it first. Each round one worker publishes a {@code RefreshEvent}, which disposes
 * of the current target, then 8 workers call the bean's scoped proxy at once; afterwards exactly one
 * target must have been built. The twin makes the same calls one at a time under an application lock,
 * and checks that each round did rebuild the target (1, not 0) and that every call returned.
 */
class RefreshableFirstTouchTest {

    private static final int THREADS = 8;
    private static final Object LOCK = new Object();

    /** Returns how many calls of the bean returned. */
    private static int run(boolean locked, int rounds) throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        AtomicInteger calls = new AtomicInteger();
        try (ApplicationContext ctx = ApplicationContext.run()) {
            Pool pool = ctx.getBean(Pool.class);
            AsyncTestRunner.run(config(THREADS, rounds).build(), () -> {
                int body = bodies.getAndIncrement();
                boolean lead = body % THREADS == 0;
                if (lead) {
                    ctx.publishEvent(new RefreshEvent());
                    Pool.reset();
                }
                AsyncTestContext.rendezvous(); // the old target is disposed of
                if (locked) {
                    synchronized (LOCK) {
                        calls.addAndGet(pool.ping());
                    }
                } else {
                    calls.addAndGet(pool.ping());
                }
                AsyncTestContext.rendezvous(); // every worker's first call has returned
                if (lead) {
                    int built = Pool.BUILT.get();
                    if (built > 1) {
                        throw new AssertionError("RefreshScope built " + built + " targets for one @Refreshable bean in round "
                                + body / THREADS + " (" + Pool.OPENED + " @PostConstruct, " + Pool.CLOSED + " @PreDestroy)");
                    }
                    if (built == 0) {
                        throw new AssertionError("no target was built after the refresh in round " + body / THREADS);
                    }
                }
            });
        }
        return calls.get();
    }

    @Test
    void threadsFirstTouchingARefreshableBeanEachBuildATarget() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false, 50));
        assertTrue(causeChain(thrown).contains("targets for one @Refreshable bean"), causeChain(thrown));
    }

    @Test
    void firstCallsUnderOneLockBuildOneTargetPerRefresh() throws Throwable {
        assertEquals(THREADS * 20, run(true, 20));
    }
}
