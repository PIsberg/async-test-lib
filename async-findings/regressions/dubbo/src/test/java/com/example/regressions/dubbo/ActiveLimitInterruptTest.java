package com.example.regressions.dubbo;

// caught-by #2012: SPEC injectInterrupts

import com.example.regressions.usefulness.Usefulness;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.config.bootstrap.DubboBootstrap;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.dubbo.Runs.causeChain;
import static com.example.regressions.dubbo.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache Dubbo 3.3.7 {@code ActiveLimitFilter}: a consumer thread interrupted while it waits for
 * an {@code actives} slot is not released. The filter catches the {@code InterruptedException} of
 * {@code rpcStatus.wait(remain)} with {@code // ignore}, so the caller keeps waiting until the slot
 * frees, then runs the call normally with its interrupt flag cleared (async-findings report 139,
 * #2012). The report saw a caller interrupted at 200 ms stay blocked 2,723 ms.
 * {@code AbstractInvoker} restores the flag and throws {@code RpcException} for the same exception.
 *
 * <p>Provider and consumer in this JVM, called in-JVM ({@code scope=local}), registry {@code N/A},
 * QoS off and the MetadataService in-JVM, so Dubbo opens no socket; the report called over
 * {@code dubbo://127.0.0.1}, and the consumer's filter chain is the same on both paths. Two workers
 * per round: one calls {@code slow} for 2,000 ms and so holds the only slot of {@code actives=1}, the
 * other calls it once the holder's call has reached the provider, and waits in the filter.
 * {@code injectInterrupts(true)} (#2041) does the interrupting and the judging (#2081): each round it
 * picks one of the two and interrupts it the first time it waits after a drawn delay, and fails the
 * round when that body returns normally with the flag cleared. That the caller stays blocked until the
 * slot frees, which the hand-built version measured, is no longer asserted: the lost flag is. A round that picks the holder interrupts its provider's sleep, which restores the
 * flag, and checks nothing about the filter; ten rounds leave one chance in 1,024 that none picks the
 * waiter. The waiter spins rather than waits for the holder, so the interrupt cannot land before the
 * filter. The twin limits the calls with the application's own {@link Semaphore} of one permit
 * instead of {@code actives}; its {@code acquire()} throws {@code InterruptedException}, which the body
 * lets out, and the twin requires at least one waiter to have given up that way.
 */
class ActiveLimitInterruptTest {

    private static final int ROUNDS = 10;
    private static final long HOLD_MS = 2_000;

    private static void run(boolean activesLimit, AtomicInteger held, AtomicInteger called, AtomicInteger gaveUp) throws Throwable {
        // scope local: the call goes through the consumer's filter chain to the provider in this JVM
        // (injvm). The dubbo protocol cannot bind to loopback only (given host 127.0.0.1 it listened on
        // every interface), so no socket is opened at all.
        ServiceConfig<Slow> service = new ServiceConfig<>();
        service.setInterface(Slow.class);
        service.setRef(new SlowService());
        service.setScope("local");
        ReferenceConfig<Slow> reference = new ReferenceConfig<>();
        reference.setInterface(Slow.class);
        reference.setScope("local");
        reference.setTimeout(10_000);
        reference.setCheck(false);
        if (activesLimit) {
            reference.setActives(1);
        }
        ApplicationConfig application = new ApplicationConfig("async-findings-regression");
        application.setQosEnable(false); // no QoS port
        // Dubbo exports its MetadataService on dubbo://0.0.0.0:20880 by default; keep it in-JVM too.
        application.setMetadataServiceProtocol("injvm");
        DubboBootstrap bootstrap = DubboBootstrap.newInstance();
        bootstrap.application(application).registry(new RegistryConfig(RegistryConfig.NO_AVAILABLE))
                .service(service).reference(reference).start();
        try {
            Slow slow = reference.get();
            slow.slow("warm", 0);
            Semaphore permit = new Semaphore(1);
            // One role per worker thread for the whole run. Up to #2092, starting the injector delayed
            // the worker the library was about to interrupt, so roles by arrival order each round gave
            // it the waiter's role every time; fixed roles keep the test independent of arrival order.
            AtomicInteger firstArrivals = new AtomicInteger();
            java.util.Map<Thread, Boolean> holders = new java.util.concurrent.ConcurrentHashMap<>();
            Usefulness.run(config(2, ROUNDS).injectInterrupts(true).build(), () -> {
                boolean holder = holders.computeIfAbsent(Thread.currentThread(), t -> firstArrivals.getAndIncrement() == 0);
                Usefulness.meet();
                if (holder) {
                    if (!activesLimit) {
                        permit.acquire();
                    }
                    try {
                        String reply = slow.slow("hold", HOLD_MS);
                        if (!"slow:hold".equals(reply)) {
                            throw new AssertionError("the holder got " + reply);
                        }
                        held.incrementAndGet();
                    } finally {
                        if (!activesLimit) {
                            permit.release();
                        }
                    }
                    return;
                }
                // The holder's call has reached the provider, so it has the only slot. Spin: a wait
                // here would take the interrupt before the call.
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
                while (!SlowService.HOLDING.tryAcquire()) {
                    if (System.nanoTime() > deadline) {
                        throw new AssertionError("the holder's call never reached the provider");
                    }
                    Thread.onSpinWait();
                }
                try {
                    if (activesLimit) {
                        slow.slow("w", 10);
                    } else {
                        permit.acquire();
                        try {
                            slow.slow("w", 10);
                        } finally {
                            permit.release();
                        }
                    }
                } catch (InterruptedException e) {
                    gaveUp.incrementAndGet();
                    throw e; // passes the interrupt on
                }
                called.incrementAndGet();
            });
        } finally {
            bootstrap.stop();
        }
    }

    @Test
    @Tag("async-finding-2012")
    void aCallerInterruptedWhileWaitingForAnActivesSlotRunsTheCallAnyway() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(true, new AtomicInteger(), new AtomicInteger(), new AtomicInteger()));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("called from ActiveLimitFilter.invoke(")
                && chain.contains("the body returned normally with the interrupt flag cleared"), chain);
    }

    @Test
    void anInterruptibleApplicationLimitPassesTheInterruptOn() throws Throwable {
        AtomicInteger held = new AtomicInteger();
        AtomicInteger called = new AtomicInteger();
        AtomicInteger gaveUp = new AtomicInteger();
        run(false, held, called, gaveUp);
        assertEquals(ROUNDS, held.get(), "holder calls that returned");
        assertTrue(gaveUp.get() > 0, "no waiter was interrupted in its acquire() (" + called + " called): the twin"
                + " checked only the holder");
    }
}
