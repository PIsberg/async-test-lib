package com.example.regressions.helidon;

// caught-by #2003: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import io.helidon.common.context.Context;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.example.regressions.helidon.Runs.causeChain;
import static com.example.regressions.helidon.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Helidon 27.0.2 {@code helidon-common-context}: {@code ListContext.ClassifiedRegistry.get} calls
 * the supplier given to {@code Context.supply} while it holds the registry's read lock, and
 * {@code register} needs the write lock (async-findings report 138, defect 2, #2003). So a supplier
 * that registers into its own context never returns (the report's thread stayed WAITING past a 5 s
 * bound), and a slow supplier holds up every {@code register} on that context (1,001 ms against 1 to
 * 2 ms with a patch that calls the supplier after releasing the lock).
 *
 * <p>Two invariants, each with its twin. A {@code get} whose supplier registers a sibling value must
 * return within 2 s; the twin's supplier only builds the value and the caller registers the sibling
 * after {@code get}, and both values must be there. And while one worker's {@code get} runs a
 * supplier, another worker's {@code register} of a different type must finish: the supplier waits up
 * to 2 s for it. The twin builds the value on the first worker and {@code register}s it, the
 * documented eager form of {@code supply}, and the other worker's {@code register} must finish
 * while the value is being built.
 */
class ContextSupplierTest {

    record Foo(String v) { }

    record Bar(String v) { }

    private static final long BOUND_MS = 2_000;

    private static void supplierRegistering(boolean registerAfterGet) throws Throwable {
        AtomicInteger checked = new AtomicInteger();
        Usefulness.run(config(2, 3).build(), () -> {
            Context ctx = Context.create();
            ctx.supply(Foo.class, () -> {
                if (!registerAfterGet) {
                    ctx.register(new Bar("b"));
                }
                return new Foo("f");
            });
            AtomicReference<Object> got = new AtomicReference<>();
            Thread getter = new Thread(() -> got.set(ctx.get(Foo.class).orElse(null)), "context-get");
            getter.setDaemon(true); // a hung get stays parked forever: a daemon does not hold the JVM
            getter.start();
            getter.join(BOUND_MS);
            if (getter.isAlive()) {
                throw new AssertionError("Context.get did not return within " + BOUND_MS
                        + " ms: its supplier registers into the same context");
            }
            if (registerAfterGet) {
                ctx.register(new Bar("b"));
            }
            if (!new Foo("f").equals(got.get()) || !ctx.get(Bar.class).map(new Bar("b")::equals).orElse(false)) {
                throw new AssertionError("the context does not hold both values: Foo " + got.get()
                        + ", Bar " + ctx.get(Bar.class));
            }
            checked.incrementAndGet();
        });
        assertEquals(6, checked.get(), "bodies that got both values");
    }

    /** One context per round, shared by its two workers. */
    private static final class Round {
        final Context ctx = Context.create();
        final CountDownLatch building = new CountDownLatch(1);
        final CountDownLatch registered = new CountDownLatch(1);
        volatile boolean registerFinishedWhileBuilding;

        Foo build() throws InterruptedException {
            building.countDown();
            registerFinishedWhileBuilding = registered.await(BOUND_MS, TimeUnit.MILLISECONDS);
            return new Foo("f");
        }
    }

    private static void registerDuringSupplier(boolean eager) throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        AtomicInteger checked = new AtomicInteger();
        Map<Integer, Round> rounds = new ConcurrentHashMap<>();
        Usefulness.run(config(2, 5).build(), () -> {
            int body = bodies.getAndIncrement();
            boolean builder = body % 2 == 0;
            Round round = rounds.computeIfAbsent(body / 2, r -> new Round());
            Usefulness.meet();
            if (builder) {
                if (eager) {
                    round.ctx.register(round.build());
                } else {
                    round.ctx.supply(Foo.class, () -> {
                        try {
                            return round.build();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(e);
                        }
                    });
                    round.ctx.get(Foo.class);
                }
            } else {
                if (!round.building.await(BOUND_MS * 5, TimeUnit.MILLISECONDS)) {
                    throw new AssertionError("the value was never built");
                }
                round.ctx.register(new Bar("b"));
                round.registered.countDown();
            }
            Usefulness.meet(); // both workers are done
            if (builder) {
                if (!round.registerFinishedWhileBuilding) {
                    throw new AssertionError("Context.register on another thread waited " + BOUND_MS
                            + " ms for the supplier: it runs under the context's read lock");
                }
                if (round.ctx.get(Foo.class).isEmpty() || round.ctx.get(Bar.class).isEmpty()) {
                    throw new AssertionError("the context does not hold both values");
                }
                checked.incrementAndGet();
            }
        });
        assertEquals(5, checked.get(), "rounds that got both values");
    }

    @Test
    @Tag("async-finding-2003")
    void aSupplierThatRegistersIntoItsOwnContextNeverReturns() {
        Throwable thrown = assertThrows(AssertionError.class, () -> supplierRegistering(false));
        assertTrue(causeChain(thrown).contains("Context.get did not return within"), causeChain(thrown));
    }

    @Test
    void registeringTheSiblingAfterGetReturnsHoldsBothValues() throws Throwable {
        supplierRegistering(true);
    }

    @Test
    @Tag("async-finding-2003")
    void aSlowSupplierHoldsUpRegisterOnAnotherThread() {
        Throwable thrown = assertThrows(AssertionError.class, () -> registerDuringSupplier(false));
        assertTrue(causeChain(thrown).contains("Context.register on another thread waited"), causeChain(thrown));
    }

    @Test
    void registeringAValueBuiltEagerlyLeavesRegisterFree() throws Throwable {
        registerDuringSupplier(true);
    }
}
