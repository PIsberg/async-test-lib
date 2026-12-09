package com.example.regressions.arc;

// caught-by #2011: INVARIANT

import io.quarkus.arc.Arc;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.arc.Runs.causeChain;
import static com.example.regressions.arc.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Quarkus ArC 4.0.1, standalone: {@code AbstractSharedContext.destroy()} snapshots the instances
 * present ({@code getAllPresent}), destroys those, then clears the whole map, and
 * {@code ComputingCache.forEachExistingValue} skips an entry still inside its supplier. So a bean
 * still in its {@code @PostConstruct} when {@code Arc.shutdown()} runs is dropped without its
 * {@code @PreDestroy}: the connection pool, executor or file handle it opened is never closed
 * (async-findings report 140, #2011). The report saw this in 40 of 40 rounds each for an
 * application-scoped bean and a singleton; with its patched context 0 of 40 rounds lost the bean.
 *
 * <p>Invariant: every bean the container created gets {@code @PreDestroy} when the container shuts
 * down. Two workers per round on a fresh container, ordered by rendezvous rather than by sleeps: one
 * looks the bean up and, from inside its {@code @PostConstruct}, waits while the other calls
 * {@code Arc.shutdown()}; afterwards the bean must have been destroyed as often as it was created.
 * The twin is the same workload with the shutdown after the lookup has returned, as an application
 * that stops its threads before shutting down does: one bean created and one destroyed per round.
 */
class ShutdownDuringCreationTest {

    @AfterEach
    void stopContainer() {
        Beans.duringInit = () -> { };
        Arc.shutdown();
    }

    /** Returns how many beans were created and destroyed over the run. */
    private static int run(Class<?> bean, boolean shutdownDuringCreation, int rounds) throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        AtomicInteger destroyed = new AtomicInteger();
        String kind = bean == Beans.App.class ? "@ApplicationScoped" : "@Singleton";
        Beans.duringInit = () -> {
            AsyncTestContext.rendezvous(); // the bean is inside @PostConstruct
            AsyncTestContext.rendezvous(); // the buggy run's shutdown has returned
        };
        AsyncTestRunner.run(config(2, rounds).timeoutMs(60_000).build(), () -> {
            int body = bodies.getAndIncrement();
            boolean creator = body % 2 == 0;
            if (!creator) {
                Boot.start();
                Beans.reset();
            }
            AsyncTestContext.rendezvous(); // a fresh container is running
            if (creator) {
                int hello = bean == Beans.App.class
                        ? Arc.container().instance(Beans.App.class).get().hello()
                        : Arc.container().instance(Beans.Sing.class).get().hello();
                if (hello != 1) {
                    throw new AssertionError("the " + kind + " bean answered " + hello);
                }
            } else {
                AsyncTestContext.rendezvous(); // the creator is inside @PostConstruct
                if (shutdownDuringCreation) {
                    Arc.shutdown();
                }
                AsyncTestContext.rendezvous();
            }
            AsyncTestContext.rendezvous(); // the lookup has returned
            if (!creator) {
                if (!shutdownDuringCreation) {
                    Arc.shutdown();
                }
                int created = Beans.CREATED.get();
                int gone = Beans.DESTROYED.get();
                if (created != gone) {
                    throw new AssertionError("a " + kind + " bean created while the container shut down never got @PreDestroy"
                            + " (created " + created + ", destroyed " + gone + ") in round " + body / 2);
                }
                if (created != 1) {
                    throw new AssertionError("expected one " + kind + " bean in round " + body / 2 + ", created " + created);
                }
                destroyed.addAndGet(gone);
            }
        });
        return destroyed.get();
    }

    @Test
    void anApplicationScopedBeanStillInPostConstructAtShutdownIsNeverDestroyed() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(Beans.App.class, true, 10));
        assertTrue(causeChain(thrown).contains("@ApplicationScoped bean created while the container shut down never got @PreDestroy"),
                causeChain(thrown));
    }

    @Test
    void aSingletonStillInPostConstructAtShutdownIsNeverDestroyed() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(Beans.Sing.class, true, 10));
        assertTrue(causeChain(thrown).contains("@Singleton bean created while the container shut down never got @PreDestroy"),
                causeChain(thrown));
    }

    @Test
    void anApplicationScopedBeanCreatedBeforeShutdownIsDestroyed() throws Throwable {
        assertEquals(20, run(Beans.App.class, false, 20));
    }

    @Test
    void aSingletonCreatedBeforeShutdownIsDestroyed() throws Throwable {
        assertEquals(20, run(Beans.Sing.class, false, 20));
    }
}
