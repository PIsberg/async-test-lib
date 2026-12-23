package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.helidon.common.context.Context;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * A Context holds a lazily supplied value whose supplier takes 300 ms. One thread asks for it; the other registers an
 * unrelated value meanwhile. The register should not wait for the supplier. A second test checks that a supplier which
 * registers into its own context returns at all.
 */
class ContextSupplierLockProbeTest {
    record Foo(String v) { }
    record Bar(String v) { }

    static volatile Context ctx;
    static volatile CountDownLatch inSupplier;
    static final AtomicInteger role = new AtomicInteger();
    static final LongAdder registers = new LongAdder();
    static final LongAdder blocked = new LongAdder();
    static final AtomicLong worstMs = new AtomicLong();

    @BeforeEachInvocation
    void slowSupplier() {
        Context c = Context.create();
        CountDownLatch entered = new CountDownLatch(1);
        c.supply(Foo.class, () -> {
            entered.countDown();
            Srv.sleep(300);
            return new Foo("f");
        });
        ctx = c;
        inSupplier = entered;
        role.set(0);
    }

    @AsyncTest(threads = 2, invocations = 10, timeoutMs = 300_000, useVirtualThreads = false)
    void getWhileRegistering() throws InterruptedException {
        if (role.getAndIncrement() == 0) {
            ctx.get(Foo.class);
        } else {
            inSupplier.await();
            long t0 = System.nanoTime();
            ctx.register(new Bar("b"));
            long ms = (System.nanoTime() - t0) / 1_000_000;
            registers.increment();
            worstMs.accumulateAndGet(ms, Math::max);
            if (ms >= 100) blocked.increment();
        }
    }

    @Test
    void supplierThatRegistersIntoItsOwnContextReturns() throws Exception {
        assertTrue(Ctx.supplierRegistersSibling(5_000), "Context.get() of a supplier that registers into the same context returned within 5 s");
    }

    @AfterAll
    static void verify() {
        System.out.println("RESULT registers=" + registers.sum() + " that waited 100 ms or more for another key's supplier=" + blocked.sum() + " longest=" + worstMs.get() + " ms");
        assertEquals(0, blocked.sum(), "register() calls held up by a supplier of another type");
    }
}
