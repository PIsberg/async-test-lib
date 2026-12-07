package com.example;

import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.pool.ConnectionPoolConfiguration;
import io.r2dbc.spi.*;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.reactivestreams.Publisher;
import reactor.core.publisher.Mono;
import se.deversity.asynctest.AsyncTest;

/**
 * Each body owns a pool of one connection with a validation query. Its driver connection dies, so createStatement
 * throws synchronously while the pool validates it; the acquire fails as expected, and afterwards the one slot must be
 * acquirable again. Fails on 1.0.2.RELEASE.
 */
class SyncThrowProbeTest {
    static final AtomicInteger lost = new AtomicInteger(), recovered = new AtomicInteger();

    @AsyncTest(threads = 4, invocations = 5, timeoutMs = 120_000, useVirtualThreads = false)
    void validationThrows() {
        var inner = Stress.h2(); var dead = new AtomicBoolean();
        ConnectionFactory f = new ConnectionFactory() {
            public Publisher<? extends Connection> create() {
                return Mono.from(inner.create()).map(c -> (Connection) java.lang.reflect.Proxy.newProxyInstance(Stress.class.getClassLoader(), new Class<?>[] {Connection.class}, (p, m, args) -> {
                    if (dead.get() && m.getName().equals("createStatement")) throw new IllegalStateException("connection is closed");
                    try { return m.invoke(c, args); } catch (java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
                }));
            }
            public ConnectionFactoryMetadata getMetadata() { return inner.getMetadata(); }
        };
        var pool = new ConnectionPool(ConnectionPoolConfiguration.builder(f).maxSize(1).validationQuery("select 1").maxAcquireTime(Duration.ofSeconds(1)).build());
        Mono.from(Mono.from(pool.create()).block().close()).block();
        dead.set(true);
        try { Mono.from(pool.create()).block(Duration.ofSeconds(3)); } catch (Throwable t) { /* expected: the dead connection is refused */ }
        dead.set(false);
        try { Mono.from(pool.create()).block(Duration.ofSeconds(2)); recovered.incrementAndGet(); } catch (Throwable t) { lost.incrementAndGet(); }
    }

    @AfterAll
    static void verify() {
        System.out.println("RESULT syncThrow recovered=" + recovered + " slotLost=" + lost);
        org.junit.jupiter.api.Assertions.assertEquals(0, lost.get(), "pools whose only slot was never returned");
    }
}
