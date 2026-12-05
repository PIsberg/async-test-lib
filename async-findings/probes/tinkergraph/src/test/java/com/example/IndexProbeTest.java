package com.example;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.util.TransactionException;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerTransactionGraph;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import se.deversity.asynctest.AfterEachInvocation;
import se.deversity.asynctest.AsyncTest;

/**
 * TinkerTransactionGraph through async-test-lib. 8 threads, each changing the indexed property of its own vertex
 * between two values in committed transactions. After every round the index lookup must agree with a scan, and no
 * commit may throw anything but TransactionException.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class IndexProbeTest {
    static final int THREADS = 8;
    static final TinkerTransactionGraph graph = TinkerTransactionGraph.open();
    static final AtomicInteger slots = new AtomicInteger();
    static final LongAdder commits = new LongAdder();
    static final Queue<String> thrown = new ConcurrentLinkedQueue<>();
    static int rounds, wrongRounds;

    static {
        graph.createIndex("colour", Vertex.class);
        for (int i = 0; i < THREADS; i++) graph.addVertex(T.id, i, "colour", "x");
        graph.tx().commit();
    }

    @AfterAll
    static void close() {
        graph.close();
    }

    @Order(1)
    @AsyncTest(threads = THREADS, invocations = 300, timeoutMs = 120_000)
    void writersOfDifferentVertices() {
        int me = Math.floorMod(slots.getAndIncrement(), THREADS);
        for (int i = 0; i < 100; i++) {
            try {
                graph.vertices(me).next().property("colour", ThreadLocalRandom.current().nextBoolean() ? "x" : "y");
                graph.tx().commit();
                commits.increment();
            } catch (TransactionException conflict) {
                graph.tx().rollback();
            } catch (RuntimeException other) {
                thrown.add(other.getClass().getSimpleName() + ": " + other.getMessage());
                graph.tx().rollback();
            }
        }
    }

    @AfterEachInvocation
    void indexAgreesWithScan() {
        rounds++;
        Map<Object, String> scan = new HashMap<>();
        graph.vertices().forEachRemaining(v -> scan.put(v.id(), v.value("colour")));
        graph.tx().rollback();
        Map<Object, String> lookup = new HashMap<>();
        for (String colour : new String[] {"x", "y"}) {
            graph.traversal().V().has("colour", colour).forEachRemaining(v -> lookup.put(v.id(), colour));
        }
        graph.tx().rollback();
        if (!scan.equals(lookup)) wrongRounds++;
    }

    @Order(2)
    @Test
    void noCommitFailedAndTheIndexAgreed() {
        System.out.println("RESULT index probe: rounds=" + rounds + " commits=" + commits + " commits that threw something else than TransactionException="
                + thrown.size() + (thrown.isEmpty() ? "" : " first " + thrown.peek()) + "; rounds where the lookup differed from a scan=" + wrongRounds);
        assertAll(() -> assertEquals(0, thrown.size()), () -> assertEquals(0, wrongRounds));
    }
}
