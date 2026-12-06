package com.example.regressions.r2dbcpool;

import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactory;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

/** An in-memory H2 database per pool, and a wait for the pool to get its slot back. */
final class Drivers {

    private static final AtomicInteger DATABASES = new AtomicInteger();

    private Drivers() { /* static helpers */ }

    static ConnectionFactory h2() {
        return ConnectionFactories.get("r2dbc:h2:mem:///regression" + DATABASES.incrementAndGet());
    }

    static int acquired(ConnectionPool pool) {
        return pool.getMetrics().orElseThrow().acquiredSize();
    }

    /** Waits up to {@code timeout} for every connection to be back in the pool; returns whether it was. */
    static boolean returned(ConnectionPool pool, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (acquired(pool) != 0) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            Thread.sleep(10);
        }
        return true;
    }
}
