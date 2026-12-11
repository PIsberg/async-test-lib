package com.example.regressions.r2dbcpool;

// caught-by #2017: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.pool.ConnectionPoolConfiguration;
import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryMetadata;
import io.r2dbc.spi.Statement;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Publisher;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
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
 * r2dbc-pool 1.0.2.RELEASE {@code ConnectionPool.create()}: when the driver throws from
 * {@code createStatement} while the pool builds the validation query, the slot of that connection
 * is never released, so the pool stays at {@code acquired=1} after the connection recovers and the
 * next acquire times out (async-findings report 142, defect 2, #2017). {@code getValidConnection}
 * builds the validation when the {@code Mono} is assembled, outside the
 * {@code onErrorResume(... ref.invalidate())} that covers an error signal.
 *
 * <p>Four workers per round, five rounds, each with a pool of one, {@code validationQuery("select 1")}
 * and {@code maxAcquireTime} 1 s over H2. Each acquires and closes once, marks its connection dead,
 * acquires again (refused), marks it alive, and then every slot must be back in its pool within
 * 2,000 ms and an acquire must succeed. The report lost 20 of 20 slots. The twin is a driver that
 * reports the dead connection through the statement's {@code Publisher}, as the R2DBC SPI does
 * for a failed execution: the dead acquire is refused with the driver's
 * {@code IllegalStateException} and every slot comes back.
 */
class ValidationThrowTest {

    private static final int THREADS = 4;
    private static final int ROUNDS = 5;
    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final String DEAD = "connection is closed";

    /** Wraps a factory whose connections fail {@code createStatement} while {@code dead} is set, by a throw or through the publisher. */
    private static ConnectionFactory dying(ConnectionFactory factory, AtomicBoolean dead, boolean throwSynchronously) {
        return new ConnectionFactory() {
            @Override
            public Publisher<? extends Connection> create() {
                return Mono.from(factory.create()).map(c -> (Connection) Proxy.newProxyInstance(
                        ValidationThrowTest.class.getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                            if (dead.get() && method.getName().equals("createStatement")) {
                                if (throwSynchronously) {
                                    throw new IllegalStateException(DEAD);
                                }
                                return failingStatement();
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

    private static Statement failingStatement() {
        return (Statement) Proxy.newProxyInstance(ValidationThrowTest.class.getClassLoader(), new Class<?>[] {Statement.class},
                (proxy, method, args) -> method.getName().equals("execute") ? Flux.error(new IllegalStateException(DEAD)) : proxy);
    }

    private static void run(boolean throwSynchronously, AtomicInteger refused, AtomicInteger reacquired) throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        Usefulness.run(config(THREADS, ROUNDS).build(), () -> {
            int body = bodies.getAndIncrement();
            AtomicBoolean dead = new AtomicBoolean();
            ConnectionPool pool = new ConnectionPool(ConnectionPoolConfiguration.builder(dying(h2(), dead, throwSynchronously))
                    .maxSize(1).validationQuery("select 1").maxAcquireTime(Duration.ofSeconds(1)).build());
            try {
                Connection first = Mono.from(pool.create()).block(WAIT);
                Mono.from(first.close()).block(WAIT);
                Usefulness.meet(); // every worker's pool holds one validated idle connection
                dead.set(true);
                String deadAcquire;
                try {
                    Connection unexpected = Mono.from(pool.create()).block(WAIT);
                    Mono.from(unexpected.close()).block(WAIT);
                    throw new AssertionError("body " + body + ": a dead connection passed validation");
                } catch (IllegalStateException e) {
                    deadAcquire = "threw " + e;
                    if (DEAD.equals(e.getMessage())) {
                        refused.incrementAndGet();
                    }
                } catch (RuntimeException e) {
                    deadAcquire = "threw " + e;
                }
                dead.set(false);
                if (!returned(pool, Duration.ofSeconds(2))) {
                    String later;
                    try {
                        Mono.from(Mono.from(pool.create()).block(WAIT).close()).block(WAIT);
                        later = "returned";
                    } catch (RuntimeException e) {
                        later = "threw " + e;
                    }
                    throw new AssertionError("body " + body + ": the slot of the connection whose validation threw was never released (acquired="
                            + acquired(pool) + " 2,000 ms after the connection recovered); the dead acquire " + deadAcquire
                            + ", and an acquire after the recovery " + later);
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
    @Tag("async-finding-2017")
    void aSynchronousThrowWhileValidatingStrandsTheSlot() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(true, new AtomicInteger(), new AtomicInteger()));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("the slot of the connection whose validation threw was never released (acquired=1"), chain);
    }

    @Test
    void aFailureSignalledByTheStatementReleasesTheSlot() throws Throwable {
        AtomicInteger refused = new AtomicInteger();
        AtomicInteger reacquired = new AtomicInteger();
        run(false, refused, reacquired);
        assertEquals(THREADS * ROUNDS, refused.get(), "dead acquires refused with the driver's IllegalStateException");
        assertEquals(THREADS * ROUNDS, reacquired.get(), "slots acquired again after the recovery");
    }
}
