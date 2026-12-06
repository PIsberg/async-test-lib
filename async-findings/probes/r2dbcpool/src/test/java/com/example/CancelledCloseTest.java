package com.example;

import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.pool.ConnectionPoolConfiguration;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import se.deversity.asynctest.AsyncTest;

/** Defect 1: a close() cancelled while the rollback is in flight strands the pool slot. Each body owns a pool of one. */
class CancelledCloseTest {
    static final AtomicInteger leaked = new AtomicInteger(), recovered = new AtomicInteger();

    @AsyncTest(threads = 4, invocations = 5, detectAll = true, timeoutMs = 120_000, useVirtualThreads = false)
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

    @AfterAll static void report() { System.out.println("RESULT cancelledClose recovered=" + recovered + " slotLost=" + leaked); }
}
