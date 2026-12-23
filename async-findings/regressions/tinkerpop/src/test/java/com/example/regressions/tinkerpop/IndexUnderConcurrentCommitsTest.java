package com.example.regressions.tinkerpop;

// caught-by #1932: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.util.TransactionException;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerTransactionGraph;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import static com.example.regressions.tinkerpop.Runs.causeChain;
import static com.example.regressions.tinkerpop.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache TinkerPop 3.8.3 {@code TinkerTransactionGraph}: commits of different vertices that share
 * an indexed value leave a committed vertex out of the index, or throw
 * {@code NullPointerException} (async-findings report 88, defects 3 and 4, #1932). No two
 * transactions touch the same element, so none may conflict. {@code TinkerTransactionalIndex.put}
 * and {@code removeContainer} are check-then-act sequences on one value's set, and a remover can
 * drop the set between another thread's steps.
 *
 * <p>Eight workers each change the indexed colour of their own vertex 100 times a round, in
 * committed transactions. After the round a lookup by colour must agree with a scan, and no commit
 * may throw anything but the documented {@code TransactionException}. The report saw 3 to 5 wrong
 * rounds in 300; this allows 3,000, and the runner stops at the first failing round. The twin is the same with every commit under one lock.
 */
class IndexUnderConcurrentCommitsTest {

    private static final int THREADS = 8;
    private static final int COMMITS = 100;

    private static void run(boolean serialized, int rounds) throws Throwable {
        TinkerTransactionGraph graph = TinkerTransactionGraph.open();
        graph.createIndex("colour", Vertex.class);
        for (int i = 0; i < THREADS; i++) {
            graph.addVertex(T.id, i, "colour", "x");
        }
        graph.tx().commit();
        AtomicInteger bodies = new AtomicInteger();
        Lock lock = new ReentrantLock();
        try {
            Usefulness.run(config(THREADS, rounds).build(), () -> {
                int body = bodies.getAndIncrement();
                int me = body % THREADS;
                for (int i = 0; i < COMMITS; i++) {
                    if (serialized) {
                        lock.lock();
                    }
                    try {
                        graph.vertices(me).next().property("colour", ThreadLocalRandom.current().nextBoolean() ? "x" : "y");
                        graph.tx().commit();
                    } catch (TransactionException conflict) {
                        graph.tx().rollback();
                    } catch (RuntimeException other) {
                        graph.tx().rollback();
                        throw new AssertionError("a commit of vertex " + me + " threw " + other, other);
                    } finally {
                        if (serialized) {
                            lock.unlock();
                        }
                    }
                }
                Usefulness.meet(); // every commit of the round is done
                if (me == 0) {
                    indexAgreesWithScan(graph, body / THREADS);
                }
            });
        } finally {
            graph.close();
        }
    }

    private static void indexAgreesWithScan(TinkerTransactionGraph graph, int round) {
        Map<Object, String> scan = new HashMap<>();
        Map<Object, String> lookup = new HashMap<>();
        try {
            graph.vertices().forEachRemaining(v -> scan.put(v.id(), v.value("colour")));
            for (String colour : new String[] {"x", "y"}) {
                graph.traversal().V().has("colour", colour).forEachRemaining(v -> lookup.put(v.id(), colour));
            }
        } finally {
            graph.tx().rollback();
        }
        if (!scan.equals(lookup)) {
            throw new AssertionError("in round " + round + " the index lookup " + lookup + " differs from a scan " + scan);
        }
    }

    @Test
    @Tag("async-finding-1932")
    void concurrentCommitsOfDifferentVerticesBreakTheIndex() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false, 3000));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("differs from a scan")
                || chain.contains("a commit of vertex") && chain.contains("NullPointerException"), chain);
    }

    @Test
    void oneCommitAtATimeKeepsTheIndexRight() throws Throwable {
        run(true, 100);
    }
}
