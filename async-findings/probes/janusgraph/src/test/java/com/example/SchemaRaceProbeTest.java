package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.apache.tinkerpop.gremlin.structure.T;
import org.janusgraph.core.JanusGraph;
import org.janusgraph.core.JanusGraphTransaction;
import org.janusgraph.core.SchemaViolationException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AfterEachInvocation;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * Each round, 8 threads share one multi-threaded transaction (graph.newTransaction()) and each adds a vertex with the
 * same new label and property key, created by automatic schema maker on first use. None may be refused. Fails on 1.2.0.
 */
class SchemaRaceProbeTest {
    static JanusGraph graph;
    static volatile JanusGraphTransaction tx;
    static final AtomicInteger round = new AtomicInteger(), calls = new AtomicInteger();
    static final LongAdder refused = new LongAdder();
    static volatile String firstRefusal;

    @BeforeAll
    static void open() throws Exception {
        graph = Graphs.open("inmemory");
    }

    @BeforeEachInvocation
    void sharedTransaction() {
        tx = graph.newTransaction();
        round.incrementAndGet();
    }

    @AsyncTest(threads = 8, invocations = 50, timeoutMs = 300_000)
    void firstUseOfANameFromSeveralThreads() {
        int r = round.get();
        calls.incrementAndGet();
        try {
            tx.addVertex(T.label, "label" + r, "key" + r, "v");
        } catch (SchemaViolationException e) {
            refused.increment();
            if (firstRefusal == null) firstRefusal = e.getMessage();
        }
    }

    @AfterEachInvocation
    void commit() {
        tx.commit();
    }

    @AfterAll
    static void verify() {
        graph.close();
        System.out.println("RESULT calls=" + calls + " refused with SchemaViolationException=" + refused + " first=" + firstRefusal);
        assertEquals(0, refused.sum(), "addVertex calls refused on the first use of a new label or key");
    }
}
