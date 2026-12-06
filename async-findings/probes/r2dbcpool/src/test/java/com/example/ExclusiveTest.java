package com.example;

import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.pool.ConnectionPoolConfiguration;
import io.r2dbc.spi.Connection;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import se.deversity.asynctest.AsyncTest;

/** Shared pool of 4 over r2dbc-h2: eight workers acquire, query and release. Two owners of one connection, or a leaked permit, would show. */
class ExclusiveTest {
    static ConnectionPool pool;
    static final java.util.Set<Object> owned = ConcurrentHashMap.newKeySet();
    static final AtomicInteger ok = new AtomicInteger(), dup = new AtomicInteger(), failed = new AtomicInteger();

    @BeforeAll static void start() { pool = new ConnectionPool(ConnectionPoolConfiguration.builder(Stress.h2()).maxSize(4).maxAcquireTime(Duration.ofSeconds(30)).build()); }

    @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void acquireQueryRelease() {
        try {
            var c = Mono.from(pool.create()).block();
            var u = Stress.under(c);
            if (!owned.add(u)) dup.incrementAndGet();
            Mono.from(c.createStatement("select 1").execute()).flatMap(r -> Mono.from(r.map((row, m) -> 1))).block();
            owned.remove(u);
            Mono.from(c.close()).block();
            ok.incrementAndGet();
        } catch (Throwable t) { failed.incrementAndGet(); }
    }

    @AfterAll static void report() { System.out.println("RESULT exclusive ok=" + ok + " dup=" + dup + " failed=" + failed + " " + Stress.metrics(pool)); pool.dispose(); }
}
