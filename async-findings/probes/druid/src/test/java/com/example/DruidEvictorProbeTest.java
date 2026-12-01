package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.alibaba.druid.pool.DruidDataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Druid with the idle evictor running every 1 ms and idle connections expiring at once, so the evictor and the
 * borrowers race for the same holders. Every borrow must still return a usable connection, never more than 4 are
 * leased, and the pool's own counters return to zero.
 */
class DruidEvictorProbeTest {
    private DruidDataSource ds;
    private final AtomicInteger leased = new AtomicInteger();
    private final AtomicInteger maxLeased = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();
    private final AtomicInteger badAnswers = new AtomicInteger();
    private final Map<String, StackTraceElement[]> firstByType = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        ds = new DruidDataSource();
        ds.setUrl("jdbc:h2:mem:e" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        ds.setMaxActive(4);
        ds.setInitialSize(0);
        ds.setMinIdle(0);
        ds.setMaxWait(30_000);
        ds.setValidationQuery("SELECT 1");
        ds.setTestWhileIdle(true);
        ds.setTestOnBorrow(false);
        ds.setTimeBetweenEvictionRunsMillis(1);
        ds.setMinEvictableIdleTimeMillis(1);
        ds.setMaxEvictableIdleTimeMillis(1);
    }

    @AfterEach
    void tearDown() throws Exception {
        long active = ds.getActiveCount();
        long pooling = ds.getPoolingCount();
        ds.close();
        firstByType.forEach((k, st) -> System.out.println("PROBE-EXC " + k + "\n  at " + String.join("\n  at ", java.util.Arrays.stream(st).limit(8).map(String::valueOf).toList())));
        System.out.println("PROBE active=" + active + " pooling=" + pooling + " maxLeased=" + maxLeased.get());
        assertEquals(0, errors.get(), "borrows that threw");
        assertEquals(0, badAnswers.get(), "queries that returned the wrong value");
        assertTrue(maxLeased.get() <= 4, "leased at once: " + maxLeased.get());
        assertEquals(0, active, "pool still counts leased connections");
    }

    @AsyncTest(threads = 6, invocations = 200, detectAll = true, timeoutMs = 300_000)
    void borrowWhileEvicting() {
        try (Connection c = ds.getConnection()) {
            maxLeased.accumulateAndGet(leased.incrementAndGet(), Math::max);
            try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT 41 + 1")) {
                r.next();
                if (r.getInt(1) != 42) badAnswers.incrementAndGet();
            }
            leased.decrementAndGet();
        } catch (Throwable e) {
            errors.incrementAndGet();
            firstByType.putIfAbsent(String.valueOf(e), e.getStackTrace());
        }
    }
}
