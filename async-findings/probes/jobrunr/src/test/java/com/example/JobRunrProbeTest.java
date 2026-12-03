package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.h2.jdbcx.JdbcConnectionPool;
import org.jobrunr.configuration.JobRunr;
import org.jobrunr.scheduling.BackgroundJob;
import org.jobrunr.server.BackgroundJobServerConfiguration;
import org.jobrunr.storage.sql.common.SqlStorageProviderFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Several callers enqueue the same job id at the same moment, over SQL storage: the job is stored
 * once and runs exactly once.
 */
public class JobRunrProbeTest {
    public static final Map<String, AtomicInteger> RUNS = new ConcurrentHashMap<>();

    public static void work(String key) {
        RUNS.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
    }

    @BeforeAll
    static void start() {
        var pool = JdbcConnectionPool.create("jdbc:h2:mem:jobs;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000", "sa", "");
        pool.setMaxConnections(30);
        JobRunr.configure()
                .useStorageProvider(SqlStorageProviderFactory.using(pool))
                .useBackgroundJobServer(BackgroundJobServerConfiguration.usingStandardBackgroundJobServerConfiguration()
                        .andPollInterval(Duration.ofSeconds(5)).andWorkerCount(8))
                .initialize();
    }

    @AfterAll
    static void stop() {
        JobRunr.destroy();
    }

    static final int THREADS = 6;
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();
    final Map<String, AtomicInteger> failures = new ConcurrentHashMap<>();
    final Map<String, UUID> ids = new ConcurrentHashMap<>();

    @AfterEach
    void check() throws Exception {
        long deadline = System.currentTimeMillis() + 90_000;
        while (RUNS.size() < ids.size() && System.currentTimeMillis() < deadline) Thread.sleep(200);
        Thread.sleep(12_000);
        long twice = RUNS.values().stream().filter(v -> v.get() > 1).count();
        System.out.println("PROBE bodies=" + bodies + " ids=" + ids.size() + " ran=" + RUNS.size() + " ranTwice=" + twice + " errors=" + errors + " " + failures);
        assertEquals(ids.size(), RUNS.size(), "an enqueued job never ran");
        assertEquals(0, twice, "a job ran twice");
        assertEquals(0, errors.get(), "enqueue threw");
    }

    @AsyncTest(threads = THREADS, invocations = 40, detectAll = true, timeoutMs = 600_000)
    void body() {
        int n = bodies.getAndIncrement();
        String key = "job-" + (n / (THREADS / 2));
        UUID id = ids.computeIfAbsent(key, k -> UUID.nameUUIDFromBytes(k.getBytes()));
        try {
            BackgroundJob.enqueue(id, () -> work(key));
        } catch (Throwable t) {
            errors.incrementAndGet();
            failures.computeIfAbsent(t.getClass().getSimpleName(), k -> new AtomicInteger()).incrementAndGet();
            if (errors.get() < 3) t.printStackTrace(System.out);
        }
    }
}
