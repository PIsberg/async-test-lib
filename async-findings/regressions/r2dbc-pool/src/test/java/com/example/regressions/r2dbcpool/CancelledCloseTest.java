package com.example.regressions.r2dbcpool;

// caught-by #2016: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.pool.ConnectionPoolConfiguration;
import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryMetadata;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Publisher;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.r2dbcpool.Drivers.acquired;
import static com.example.regressions.r2dbcpool.Drivers.h2;
import static com.example.regressions.r2dbcpool.Drivers.returned;
import static com.example.regressions.r2dbcpool.Runs.causeChain;
import static com.example.regressions.r2dbcpool.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * r2dbc-pool 1.0.2.RELEASE {@code PooledConnection.close()}: a caller that cancels {@code close()}
 * while the rollback of an open transaction runs never gets the pool slot back, and a retried
 * {@code close()} throws {@code IllegalStateException} (async-findings report 142, defect 1,
 * #2016). {@code close()} is the cleanup, which sets {@code closed} when it is subscribed, then
 * {@code ref.release()}; a cancel during the cleanup drops the release, and nothing invalidates the
 * slot either.
 *
 * <p>Four workers per round, five rounds, each with a pool of one over H2 whose rollback takes
 * 200 ms longer, as over a network (the report used 50 ms). Each begins a transaction, subscribes
 * to {@code close()} and cancels that subscription 20 ms later, as a timed out request would. Every
 * slot must be back in its pool within 2,000 ms. The report lost 20 of 20 slots. The twin waits for
 * {@code close()} to complete instead of cancelling it, and asserts that every rollback ran and the
 * slot can be acquired again.
 */
class CancelledCloseTest {

    private static final int THREADS = 4;
    private static final int ROUNDS = 5;
    private static final Duration ROLLBACK_DELAY = Duration.ofMillis(200);
    private static final Duration WAIT = Duration.ofSeconds(10);

    /** Wraps a factory so that {@code rollbackTransaction} starts {@link #ROLLBACK_DELAY} late and counts the rollbacks that complete. */
    private static ConnectionFactory slowRollback(ConnectionFactory factory, AtomicInteger rollbacks) {
        return new ConnectionFactory() {
            @Override
            public Publisher<? extends Connection> create() {
                return Mono.from(factory.create()).map(c -> (Connection) Proxy.newProxyInstance(
                        CancelledCloseTest.class.getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                            if (method.getName().equals("rollbackTransaction") && args == null) {
                                return Mono.from(c.rollbackTransaction()).delaySubscription(ROLLBACK_DELAY)
                                        .doOnSuccess(done -> rollbacks.incrementAndGet());
                            }
                            try {
                                return method.invoke(c, args);
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                        }));
            }

            @Override
            public ConnectionFactoryMetadata getMetadata() {
                return factory.getMetadata();
            }
        };
    }

    private static void run(boolean cancel, AtomicInteger rollbacks, AtomicInteger reacquired) throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        Usefulness.run(config(THREADS, ROUNDS).build(), () -> {
            int body = bodies.getAndIncrement();
            ConnectionPool pool = new ConnectionPool(ConnectionPoolConfiguration.builder(slowRollback(h2(), rollbacks))
                    .maxSize(1).build());
            try {
                Connection connection = Mono.from(pool.create()).block(WAIT);
                Mono.from(connection.beginTransaction()).block(WAIT);
                Usefulness.meet(); // every worker holds its only connection, in a transaction
                if (cancel) {
                    Disposable closing = Mono.from(connection.close()).subscribe();
                    Thread.sleep(20);
                    closing.dispose(); // the caller gave up, the rollback is still running
                } else {
                    Mono.from(connection.close()).block(WAIT);
                }
                if (!returned(pool, Duration.ofSeconds(2))) {
                    String retried;
                    try {
                        Mono.from(connection.close()).block(WAIT);
                        retried = "returned";
                    } catch (IllegalStateException e) {
                        retried = "threw " + e;
                    }
                    throw new AssertionError("body " + body + ": the cancelled close() never returned the pool slot (acquired="
                            + acquired(pool) + " 2,000 ms later), and a retried close() " + retried);
                }
                Connection next = Mono.from(pool.create()).block(WAIT);
                Mono.from(next.close()).block(WAIT);
                reacquired.incrementAndGet();
            } finally {
                pool.dispose();
            }
        });
    }

    @Test
    @Tag("async-finding-2016")
    void cancellingCloseDuringTheRollbackNeverReturnsTheSlot() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(true, new AtomicInteger(), new AtomicInteger()));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("the cancelled close() never returned the pool slot (acquired=1")
                && chain.contains("a retried close() threw java.lang.IllegalStateException"), chain);
    }

    @Test
    void waitingForCloseReturnsTheSlotAfterTheRollback() throws Throwable {
        AtomicInteger rollbacks = new AtomicInteger();
        AtomicInteger reacquired = new AtomicInteger();
        run(false, rollbacks, reacquired);
        assertEquals(THREADS * ROUNDS, rollbacks.get(), "rollbacks that completed");
        assertEquals(THREADS * ROUNDS, reacquired.get(), "slots acquired again after close()");
    }
}
