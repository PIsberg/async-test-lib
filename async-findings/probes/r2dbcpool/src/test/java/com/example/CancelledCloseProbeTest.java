package com.example;

import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.pool.ConnectionPoolConfiguration;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import se.deversity.asynctest.AsyncTest;

/**
 * Each body owns a pool of one connection whose rollback takes 50 ms. close() of a connection in a transaction is
 * subscribed and cancelled 10 ms later, while the rollback runs; afterwards the one slot must be acquirable again.
 * Fails on 1.0.2.RELEASE.
 */
class CancelledCloseProbeTest {
    static final AtomicInteger leaked = new AtomicInteger(), recovered = new AtomicInteger();

    @AsyncTest(threads = 4, invocations = 5, timeoutMs = 120_000, useVirtualThreads = false)
    void cancelCloseDuringRollback() throws Exception {
        var pool = new ConnectionPool(ConnectionPoolConfiguration.builder(Stress.slowRollback(Stress.h2(), 50)).maxSize(1).build());
        var c = Mono.from(pool.create()).block();
        Mono.from(c.beginTransaction()).block();
        Disposable d = Mono.from(c.close()).subscribe();
        Thread.sleep(10);
        d.dispose();
        Thread.sleep(120);
        try { Mono.from(pool.create()).block(Duration.ofSeconds(1)); recovered.incrementAndGet(); } catch (Throwable t) { leaked.incrementAndGet(); }
    }

    @AfterAll
    static void verify() {
        System.out.println("RESULT cancelledClose recovered=" + recovered + " slotLost=" + leaked);
        org.junit.jupiter.api.Assertions.assertEquals(0, leaked.get(), "pools whose only slot was never returned");
    }
}
