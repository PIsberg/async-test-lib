package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicInteger;
import org.apache.tinkerpop.gremlin.structure.T;
import org.janusgraph.core.JanusGraph;
import org.janusgraph.core.JanusGraphTransaction;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import se.deversity.asynctest.AsyncTest;

/** JanusGraph through async-test-lib: a LOCK unique index, one threaded transaction, and a timed out read loop. */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class JanusProbeTest {
    static final int THREADS = 8;
    static final int ROUNDS = 50;
    static JanusGraph unique, shared, bdb;
    static final AtomicInteger uniqueCalls = new AtomicInteger(), sharedCalls = new AtomicInteger(), threw = new AtomicInteger();
    static final JanusGraphTransaction[] txs = new JanusGraphTransaction[ROUNDS];

    @BeforeAll
    static void open() throws Exception {
        unique = Graphs.open("inmemory");
        shared = Graphs.open("inmemory");
        bdb = Graphs.open("berkeleyje");
    }

    @AfterAll
    static void close() {
        unique.close();
        shared.close();
        bdb.close();
    }

    /** Control: separate transactions claim one name under a unique index with ConsistencyModifier.LOCK. */
    @Order(1)
    @AsyncTest(threads = THREADS, invocations = ROUNDS, timeoutMs = 300_000)
    void uniqueName() {
        String name = "u" + uniqueCalls.getAndIncrement() / THREADS;
        JanusGraphTransaction tx = unique.newTransaction();
        try {
            if (!tx.traversal().V().has("name", name).hasNext()) {
                tx.addVertex("name", name);
            }
            tx.commit();
        } catch (org.janusgraph.core.JanusGraphException e) {
            if (tx.isOpen()) tx.rollback();
        }
    }

    @Order(2)
    @Test
    void uniqueNameIsUnique() {
        int wrong = 0;
        JanusGraphTransaction tx = unique.newTransaction();
        for (int r = 0; r < ROUNDS; r++) {
            if (tx.traversal().V().has("name", "u" + r).count().next() != 1) wrong++;
        }
        tx.rollback();
        System.out.println("RESULT uniqueName: wrong rounds=" + wrong);
        assertEquals(0, wrong);
    }

    /** All threads of a round use one threaded transaction and the same new label and key (automatic schema). */
    @Order(3)
    @AsyncTest(threads = THREADS, invocations = ROUNDS, timeoutMs = 300_000)
    void threadedTransaction() {
        int round = sharedCalls.getAndIncrement() / THREADS;
        JanusGraphTransaction tx;
        synchronized (txs) {
            if (txs[round] == null) txs[round] = shared.newTransaction();
            tx = txs[round];
        }
        try {
            tx.addVertex(T.label, "label" + round, "key" + round, "v");
        } catch (org.janusgraph.core.SchemaViolationException e) {
            threw.incrementAndGet();
        }
    }

    @Order(4)
    @Test
    void threadedTransactionAddedEveryVertex() {
        for (JanusGraphTransaction tx : txs) {
            if (tx != null) tx.commit();
        }
        System.out.println("RESULT threadedTransaction: calls=" + sharedCalls + " that threw SchemaViolationException=" + threw);
        assertEquals(0, threw.get());
    }

    /** Reads until the run times out; the library then interrupts the workers. */
    @Order(5)
    @AsyncTest(threads = 2, invocations = 1, timeoutMs = 3000)
    void readsUntilTimedOut() {
        long end = System.nanoTime() + 20_000_000_000L;
        while (System.nanoTime() < end && !Thread.currentThread().isInterrupted()) {
            JanusGraphTransaction tx = bdb.newTransaction();
            try {
                tx.traversal().V().has("name", "none").hasNext();
                tx.commit();
            } finally {
                if (tx.isOpen()) tx.rollback();
            }
        }
    }

    @Order(6)
    @Test
    void graphStillWorksAfterwards() throws InterruptedException {
        Thread.sleep(3000);
        JanusGraphTransaction tx = bdb.newTransaction();
        tx.addVertex("name", "later");
        tx.commit();
        System.out.println("RESULT after the timeout: a new commit works");
    }
}
