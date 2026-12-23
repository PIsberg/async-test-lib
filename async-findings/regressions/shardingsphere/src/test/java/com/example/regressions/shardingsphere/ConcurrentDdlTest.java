package com.example.regressions.shardingsphere;

// caught-by #2005: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import static com.example.regressions.shardingsphere.Runs.causeChain;
import static com.example.regressions.shardingsphere.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache ShardingSphere JDBC 5.5.3: overlapping {@code CREATE TABLE} and {@code DROP TABLE} through
 * one shared {@code ShardingSphereDataSource} corrupt the metadata every connection shares
 * (async-findings report 136, #2005). {@code MemoryRepository} keeps the metadata in a plain
 * {@code TreeMap}, and {@code SingleMutableDataNodeRuleAttribute.put} writes a {@code HashMap} and a
 * {@code LinkedList} from whichever thread ran the DDL. The application sees a table it has just
 * created reported missing ({@code TableNotFoundException}, sometimes for the sharded
 * {@code t_order} itself), {@code ConcurrentModificationException}, {@code NullPointerException} or
 * {@code ArrayIndexOutOfBoundsException} out of a plain statement, or threads spinning in the
 * corrupted {@code TreeMap} until the round times out. The report saw 94 to 105 of 320 cycles fail.
 *
 * <p>The invariant: a connection that creates its own table can insert into it, count it and drop
 * it, whatever other connections of the same data source do at the time. Each round lines 8
 * workers up and lets each run that cycle on its own table at once. In about 20 local runs the
 * first round already failed; the runner stops at the first failing round, so the 50-round cap
 * costs time only when the defect does not show. A hang is given 60 seconds and accepted as the
 * same defect, since the report traced it to the corrupted {@code TreeMap}.
 *
 * <p>The twin runs the same 8 workers and the same cycle, each whole cycle under one lock (the
 * report's {@code lockall} control: 160 of 160 clean), and checks that all 160 cycles completed.
 * It runs first, and the build gives each test class its own JVM, so the threads and pools a
 * failed concurrent run may leave behind never reach it. The report's cycle also inserted into
 * {@code t_order}; that insert is left out because every CREATE or DROP rebuilds the Snowflake
 * generator, which can reissue a key in the same millisecond with no statement overlapping it, so
 * the locked twin got a duplicate {@code order_id} in 2 of about 30 local runs. That is #2006's
 * defect ({@link SnowflakeKeyAfterDdlTest}), not this one.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ConcurrentDdlTest {

    private static final int THREADS = 8;

    /** What the report saw a corrupted metadata store throw, plus each runner's word for a hang. */
    private static final List<String> SYMPTOMS = List.of("TableNotFoundException", "ConcurrentModificationException",
            "NullPointerException", "ArrayIndexOutOfBoundsException", "Invocation round timed out",
            "did not finish in"); // the plain runner's timeout under -Dasyncfindings.mode=plain (#2083)

    private static void run(DataSource ds, boolean wholeCycleLocked, int rounds, long timeoutMs, AtomicInteger cycles)
            throws Throwable {
        AtomicInteger tables = new AtomicInteger();
        ReentrantLock lock = new ReentrantLock();
        Usefulness.run(config(THREADS, rounds).timeoutMs(timeoutMs).build(), () -> {
            String table = "t_ddl_" + tables.getAndIncrement();
            Usefulness.meet(); // the round's 8 cycles start together
            if (wholeCycleLocked) {
                lock.lock();
            }
            try {
                cycle(ds, table);
                cycles.incrementAndGet();
            } finally {
                if (wholeCycleLocked) {
                    lock.unlock();
                }
            }
        });
    }

    /** Create, insert, count and drop the worker's own table. */
    private static void cycle(DataSource ds, String table) {
        String step = "CREATE TABLE " + table;
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE " + table + " (id INT PRIMARY KEY, v VARCHAR(10))");
            step = "INSERT INTO " + table;
            s.execute("INSERT INTO " + table + " VALUES (1, 'a')");
            step = "SELECT count(*) FROM " + table;
            try (ResultSet r = s.executeQuery("SELECT count(*) FROM " + table)) {
                r.next();
                assertEquals(1, r.getInt(1), table + " holds the row just inserted");
            }
            step = "DROP TABLE " + table;
            s.execute("DROP TABLE " + table);
        } catch (SQLException | RuntimeException e) {
            throw new AssertionError("DDL cycle failed at " + step + ": " + e, e);
        }
    }

    @Test
    @Order(1)
    void withEachCycleUnderOneLockEveryCycleCompletes() throws Throwable {
        DataSource ds = Shards.open();
        try {
            AtomicInteger cycles = new AtomicInteger();
            run(ds, true, 20, 240_000, cycles);
            assertEquals(THREADS * 20, cycles.get(), "cycles completed, each counting its own row");
        } finally {
            Shards.close(ds);
        }
    }

    @Test
    @Tag("async-finding-2005")
    @Order(2)
    void overlappingDdlCorruptsTheSharedMetadata() throws Exception {
        DataSource ds = Shards.open();
        Throwable thrown;
        try {
            thrown = assertThrows(Throwable.class, () -> run(ds, false, 50, 60_000, new AtomicInteger()));
        } finally {
            Shards.close(ds);
        }
        String chain = causeChain(thrown);
        assertTrue(chain.contains("DDL cycle failed at") || chain.contains("Invocation round timed out")
                || chain.contains("did not finish in"), chain);
        assertTrue(SYMPTOMS.stream().anyMatch(chain::contains), chain);
    }
}
