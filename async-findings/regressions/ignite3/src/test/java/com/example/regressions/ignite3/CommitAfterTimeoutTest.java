package com.example.regressions.ignite3;

import org.apache.ignite.table.KeyValueView;
import org.apache.ignite.table.Tuple;
import org.apache.ignite.tx.Transaction;
import org.apache.ignite.tx.TransactionOptions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestRunner;

import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.ignite3.EmbeddedNode.key;
import static com.example.regressions.ignite3.EmbeddedNode.value;
import static com.example.regressions.ignite3.Runs.causeChain;
import static com.example.regressions.ignite3.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache Ignite 3.1.0, one embedded node: {@code Transaction.commit()} returns normally for a
 * read-write transaction that Ignite has already rolled back because it outlived its timeout, and
 * the write is gone (async-findings report 80, #1917; upstream IGNITE-24233, open since
 * 2025-01-16). {@code TransactionExpirationRegistry} rolls the transaction back and completes its
 * finish future; {@code ReadWriteTransactionImpl.finish} hands that same future to the later
 * commit, so the commit completes with the rollback's success. The report saw this from
 * {@code commit}, {@code commitAsync}, {@code runInTransaction} and its async form, from the
 * embedded API and the thin client, and as 2 of about 75 committed increments missing from a
 * counter 8 threads updated.
 *
 * <p>Each of 4 workers per round writes 1 over 0 in a row of its own, in a transaction with a
 * 1000 ms timeout whose work takes 3000 ms, then commits and reads the row back. The invariant: a
 * commit that returns normally has stored its write, so the row holds 1. Nothing races, so a
 * single round shows it; 3 rounds of 4 (12 executions) leave room for a slow expiration check. The
 * twin runs the same work under a 60000 ms timeout, which the documentation names as the way to
 * give a transaction the time it needs, and asserts that all 12 commits stored their row.
 *
 * <p>A release that fixes IGNITE-24233 makes the late commit throw a
 * {@code TransactionException} instead, which turns the first test red: the signal to update the
 * report and move the pin.
 */
class CommitAfterTimeoutTest {

    private static final int THREADS = 4;
    private static final int ROUNDS = 3;
    private static final int EXECUTIONS = THREADS * ROUNDS;
    private static final long WORK_MS = 3_000;

    private static EmbeddedNode node;

    @BeforeAll
    static void start() throws Exception {
        node = EmbeddedNode.start();
    }

    @AfterAll
    static void stop() {
        if (node != null) {
            node.close();
        }
    }

    /** Runs the workload on a fresh table; returns how many commits returned and stored their row. */
    private static int run(String table, long timeoutMs) throws Throwable {
        node.sql("CREATE TABLE " + table + " (id INT PRIMARY KEY, v BIGINT)");
        for (int i = 0; i < EXECUTIONS; i++) {
            node.sql("INSERT INTO " + table + " VALUES (?, ?)", i, 0L);
        }
        KeyValueView<Tuple, Tuple> kv = node.kv(table);
        AtomicInteger tickets = new AtomicInteger();
        AtomicInteger stored = new AtomicInteger();
        AsyncTestRunner.run(config(THREADS, ROUNDS).build(), () -> {
            int id = tickets.getAndIncrement();
            Transaction tx = node.ignite.transactions().begin(new TransactionOptions().timeoutMillis(timeoutMs));
            kv.put(tx, key(id), value(1));
            Thread.sleep(WORK_MS);
            tx.commit();
            long v = kv.get(null, key(id)).longValue("v");
            if (v != 1) {
                throw new AssertionError("commit() returned normally for a transaction with a " + timeoutMs
                        + " ms timeout and " + WORK_MS + " ms of work, but row " + id + " holds " + v + ", not 1");
            }
            stored.incrementAndGet();
        });
        return stored.get();
    }

    @Test
    void commitAfterTheTimeoutReportsSuccessForAWriteIgniteRolledBack() {
        Throwable thrown = assertThrows(Throwable.class, () -> run("late", 1_000));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("commit() returned normally for a transaction with a 1000 ms timeout")
                && chain.contains("holds 0, not 1"), chain);
    }

    @Test
    void commitWithinTheTimeoutStoresEveryWrite() throws Throwable {
        assertEquals(EXECUTIONS, run("in_time", 60_000));
        assertEquals(EXECUTIONS, node.number("SELECT SUM(v) FROM in_time"));
    }
}
