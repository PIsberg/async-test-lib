package com.example;

import static com.example.Node.key;
import static com.example.Node.value;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.ignite.tx.Transaction;
import org.apache.ignite.tx.TransactionOptions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import se.deversity.asynctest.AsyncTest;

/** Eight threads against one embedded Ignite 3 node. */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class Ignite3ProbeTest {
    static Node node;
    static final AtomicInteger increments = new AtomicInteger();
    static final AtomicInteger tickets = new AtomicInteger();
    static final AtomicInteger acknowledged = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        node = Node.start();
        Plain.node = node;
        Plain.accounts("counter", 1, 0);
        Plain.accounts("slow", 64, 0);
    }

    @AfterAll
    static void stop() {
        node.close();
    }

    /** Control: SQL increments under contention, retried until they commit. */
    @Order(1)
    @AsyncTest(threads = 8, invocations = 10, timeoutMs = 600_000)
    void increment() {
        for (int attempt = 0; attempt < 500; attempt++) {
            Transaction tx = node.ignite.transactions().begin();
            try {
                node.ignite.sql().execute(tx, "UPDATE counter SET v = v + 1 WHERE id = 0").close();
                tx.commit();
                increments.incrementAndGet();
                return;
            } catch (RuntimeException e) {
                tx.rollback();
                Plain.pause(1 + ThreadLocalRandom.current().nextInt(20));
            }
        }
        throw new IllegalStateException("never committed");
    }

    @Order(2)
    @Test
    void everyIncrementIsThere() {
        assertEquals(increments.get(), node.number(null, "SELECT v FROM counter WHERE id = 0"));
    }

    /**
     * Each execution writes its own row in a transaction that takes longer than its timeout. No contention. Every write
     * the caller was told succeeded must be stored; a write the caller was told failed must not be.
     */
    @Order(3)
    @AsyncTest(threads = 8, invocations = 4, timeoutMs = 600_000)
    void slowTransaction() {
        int id = tickets.getAndIncrement();
        try {
            node.ignite.transactions().runInTransaction(tx -> {
                node.kv("slow").put(tx, key(id), value(1));
                Plain.pause(1_500);
            }, new TransactionOptions().timeoutMillis(500));
            acknowledged.incrementAndGet();
        } catch (RuntimeException e) {
            // the caller is told the write did not happen: that is a correct answer
            refused.merge(e.getClass().getSimpleName(), 1, Integer::sum);
        }
    }

    static final java.util.Map<String, Integer> refused = new java.util.concurrent.ConcurrentHashMap<>();

    @Order(4)
    @Test
    void everyAcknowledgedWriteIsStored() {
        long stored = node.number(null, "SELECT SUM(v) FROM slow");
        System.out.println("acknowledged=" + acknowledged.get() + " stored=" + stored + " refused=" + refused);
        assertEquals(acknowledged.get(), stored);
    }
}
