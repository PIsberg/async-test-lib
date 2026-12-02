package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.h2.jdbcx.JdbcConnectionPool;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Two schedulers over one table, while six threads schedule one-time tasks into them, each id
 * offered twice: every id is accepted once and executed exactly once.
 */
class SchedulerProbeTest {
    static JdbcConnectionPool pool;
    static final Map<String, AtomicInteger> RUNS = new ConcurrentHashMap<>();
    static OneTimeTask<Void> task;
    static final Scheduler[] NODES = new Scheduler[2];

    @BeforeAll
    static void start() throws Exception {
        pool = JdbcConnectionPool.create("jdbc:h2:mem:sched;DB_CLOSE_DELAY=-1", "sa", "");
        pool.setMaxConnections(30);
        try (Connection c = pool.getConnection(); Statement s = c.createStatement()) {
            s.execute("create table scheduled_tasks (task_name varchar(100), task_instance varchar(100), task_data blob, "
                    + "execution_time timestamp with time zone, picked bit, picked_by varchar(50), "
                    + "last_success timestamp with time zone, last_failure timestamp with time zone, "
                    + "consecutive_failures int, last_heartbeat timestamp with time zone, version bigint, priority smallint, "
                    + "primary key (task_name, task_instance))");
        }
        task = Tasks.oneTime("probe", Void.class).execute((instance, context) ->
                RUNS.computeIfAbsent(instance.getId(), k -> new AtomicInteger()).incrementAndGet());
        for (int i = 0; i < NODES.length; i++) {
            NODES[i] = Scheduler.create(pool, task).threads(4).pollingInterval(Duration.ofMillis(10)).build();
            NODES[i].start();
        }
    }

    @AfterAll
    static void stop() {
        for (Scheduler s : NODES) s.stop();
        pool.dispose();
    }

    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger accepted = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @AfterEach
    void check() throws InterruptedException {
        int ids = bodies.get() / 2;
        long end = System.nanoTime() + 60_000_000_000L;
        while (RUNS.size() < ids && System.nanoTime() < end) Thread.sleep(20);
        Thread.sleep(500);
        long twice = RUNS.values().stream().filter(v -> v.get() > 1).count();
        System.out.println("PROBE bodies=" + bodies + " ids=" + ids + " accepted=" + accepted + " executedIds=" + RUNS.size() + " executedTwice=" + twice + " errors=" + errors);
        assertEquals(0, errors.get(), "a scheduler call threw");
        assertEquals(ids, RUNS.size(), "a scheduled task never ran");
        assertEquals(0, twice, "a one-time task ran twice");
        assertEquals(ids, accepted.get(), "one id was accepted twice, or not at all");
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.getAndIncrement();
        // two bodies of a round offer the same id, due an hour from now so no execution can free it in between
        String id = "id-" + (n / 2);
        try {
            if (NODES[n % 2].scheduleIfNotExists(task.instance(id), Instant.now().plusSeconds(1))) accepted.incrementAndGet();
        } catch (Throwable t) {
            if (errors.incrementAndGet() < 4) t.printStackTrace(System.out);
        }
    }
}
