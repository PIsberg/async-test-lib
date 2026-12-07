package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * One shared ShardingSphere DataSource; t_order has Snowflake keys. While one background thread creates and drops a single
 * table in a loop (each DDL rebuilds the rules), 8 threads insert into t_order. No generated key may be issued twice.
 * Fails on 5.5.3.
 */
class KeyDupProbeTest {
    static DataSource dataSource;
    static Thread ddl;
    static final AtomicBoolean stop = new AtomicBoolean();
    static final LongAdder inserted = new LongAdder(), duplicateKeys = new LongAdder(), otherErrors = new LongAdder(), ddlRounds = new LongAdder();

    @BeforeAll
    static void start() throws Exception {
        dataSource = Smoke.make("keydupprobe");
        ddl = new Thread(() -> {
            for (int i = 0; !stop.get(); i++) {
                try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
                    s.execute("CREATE TABLE t_k" + i + " (id INT PRIMARY KEY)");
                    s.execute("DROP TABLE t_k" + i);
                    ddlRounds.increment();
                } catch (Exception e) {
                    // counted only through the inserts
                }
            }
        }, "ddl");
        ddl.setDaemon(true);
        ddl.start();
    }

    @AsyncTest(threads = 8, invocations = 300, timeoutMs = 600_000, useVirtualThreads = false)
    void insertOrders() {
        int user = (int) (Thread.currentThread().threadId() % 8);
        for (int i = 0; i < 10; i++) {
            try (Connection c = dataSource.getConnection();
                    PreparedStatement p = c.prepareStatement("INSERT INTO t_order(user_id,status) VALUES(?,?)")) {
                p.setInt(1, user);
                p.setString(2, "s");
                p.executeUpdate();
                inserted.increment();
            } catch (SQLException e) {
                if (String.valueOf(e.getMessage()).contains("Unique index or primary key")) duplicateKeys.increment();
                else otherErrors.increment();
            }
        }
    }

    @AfterAll
    static void verify() throws Exception {
        stop.set(true);
        ddl.join(30_000);
        System.out.println("RESULT inserted=" + inserted + " rejected as duplicate key=" + duplicateKeys + " other errors=" + otherErrors + " ddl rounds=" + ddlRounds);
        assertEquals(0, duplicateKeys.sum(), "inserts rejected because their generated key had already been issued");
    }
}
