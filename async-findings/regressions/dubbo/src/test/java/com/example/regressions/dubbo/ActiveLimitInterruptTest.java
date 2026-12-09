package com.example.regressions.dubbo;

// caught-by #2012: INVARIANT

import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.config.bootstrap.DubboBootstrap;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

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
 * per round, three rounds: one calls {@code slow} for 2,000 ms and so holds the only slot of {@code actives=1}, the
 * other calls it once the holder's call has reached the provider and is interrupted 200 ms into its
 * wait; only a caller that waited at least those 200 ms and then ran the call counts as the defect. An interrupted caller must
 * give up with its flag set rather than run the call. The twin limits the calls with the
 * application's own {@link Semaphore} of one permit instead of {@code actives}; its
 * {@code acquire()} throws {@code InterruptedException}, the waiter gives up within 1,000 ms with
 * its flag restored, and the holder's call returns each round.
 */
class ActiveLimitInterruptTest {

    private static final int ROUNDS = 3;
    private static final long HOLD_MS = 2_000;
    private static final long INTERRUPT_AFTER_MS = 200;

    private static void run(boolean activesLimit, AtomicInteger held, AtomicInteger gaveUp) throws Throwable {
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
            AtomicInteger bodies = new AtomicInteger();
            AsyncTestRunner.run(config(2, ROUNDS).build(), () -> {
                int body = bodies.getAndIncrement();
                boolean holder = body % 2 == 0;
                AsyncTestContext.rendezvous();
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
                } else {
                    // the holder's call has reached the provider, so it has the only slot
                    if (!SlowService.HOLDING.tryAcquire(10, java.util.concurrent.TimeUnit.SECONDS)) {
                        throw new AssertionError("the holder's call never reached the provider");
                    }
                    Thread waiter = Thread.currentThread();
                    Thread interrupter = new Thread(() -> {
                        try {
                            Thread.sleep(INTERRUPT_AFTER_MS);
                        } catch (InterruptedException e) {
                            return;
                        }
                        waiter.interrupt();
                    }, "interrupter");
                    interrupter.start();
                    long start = System.nanoTime();
                    long blocked;
                    String outcome;
                    boolean flag;
                    try {
                        if (activesLimit) {
                            outcome = "returned " + slow.slow("w", 10);
                        } else {
                            permit.acquire();
                            try {
                                outcome = "returned " + slow.slow("w", 10);
                            } finally {
                                permit.release();
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        outcome = "gave up with " + e.getClass().getSimpleName();
                    } finally {
                        blocked = (System.nanoTime() - start) / 1_000_000;
                        flag = Thread.interrupted(); // read and clear: the runner's barrier must not see this test's interrupt
                        interrupter.join();
                    }
                    // a defect needs a real wait: a call that ran without waiting proves nothing
                    if (outcome.startsWith("returned") && !flag && blocked >= INTERRUPT_AFTER_MS) {
                        throw new AssertionError("the caller interrupted while waiting for an actives slot ran the call: it was blocked "
                                + blocked + " ms, " + outcome + ", and its interrupt flag is cleared");
                    }
                    if (!flag || blocked > 1_000) {
                        throw new AssertionError("the interrupted caller took " + blocked + " ms and " + outcome + ", interrupt flag " + flag);
                    }
                    gaveUp.incrementAndGet();
                }
            });
        } finally {
            bootstrap.stop();
        }
    }

    @Test
    void aCallerInterruptedWhileWaitingForAnActivesSlotRunsTheCallAnyway() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(true, new AtomicInteger(), new AtomicInteger()));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("the caller interrupted while waiting for an actives slot ran the call")
                && chain.contains("returned slow:w, and its interrupt flag is cleared"), chain);
    }

    @Test
    void anInterruptibleApplicationLimitReleasesTheInterruptedCaller() throws Throwable {
        AtomicInteger held = new AtomicInteger();
        AtomicInteger gaveUp = new AtomicInteger();
        run(false, held, gaveUp);
        assertEquals(ROUNDS, held.get(), "holder calls that returned");
        assertEquals(ROUNDS, gaveUp.get(), "interrupted callers that gave up with the flag set");
    }
}
