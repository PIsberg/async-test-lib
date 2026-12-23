package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.configuration2.BaseConfiguration;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerTransactionGraph;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * A TinkerTransactionGraph with a graphLocation. A first session saves 100 vertices. A second session runs concurrent
 * transactions (half of 8 threads add an edge a->b for each of 100 fresh pairs of vertices, the other half remove a or
 * b) and closes the graph. Whatever the second session does, the file must still hold the 100 vertices saved before it.
 */
class SaveProbeTest {
    static final int THREADS = 8, PAIRS = 100, SAVED = 100;
    static final File FILE = new File("target/save-probe.json");
    static TinkerTransactionGraph graph;
    static final AtomicInteger slots = new AtomicInteger(), ids = new AtomicInteger(1_000_000);
    static final int[][] pairs = new int[PAIRS][];

    static TinkerTransactionGraph open() {
        BaseConfiguration conf = new BaseConfiguration();
        conf.setProperty("gremlin.tinkergraph.graphLocation", FILE.getPath());
        conf.setProperty("gremlin.tinkergraph.graphFormat", "graphson");
        return TinkerTransactionGraph.open(conf);
    }

    @BeforeAll
    static void firstSessionSaves() throws Exception {
        FILE.delete();
        TinkerTransactionGraph first = open();
        for (int i = 1; i <= SAVED; i++) first.addVertex(T.id, i, "saved", true);
        first.tx().commit();
        first.close();
        graph = open();
    }

    @BeforeEachInvocation
    void freshPairs() {
        for (int i = 0; i < PAIRS; i++) {
            pairs[i] = new int[] {ids.incrementAndGet(), ids.incrementAndGet()};
            graph.addVertex(T.id, pairs[i][0]);
            graph.addVertex(T.id, pairs[i][1]);
        }
        graph.tx().commit();
    }

    @AsyncTest(threads = THREADS, invocations = 40, timeoutMs = 120_000)
    void addEdgesWhileVerticesAreRemoved() {
        int me = Math.floorMod(slots.getAndIncrement(), THREADS);
        for (int i = 0; i < PAIRS; i++) {
            int[] pair = pairs[i];
            try {
                if (me % 2 == 0) {
                    var a = graph.vertices(pair[0]);
                    var b = graph.vertices(pair[1]);
                    if (a.hasNext() && b.hasNext()) a.next().addEdge("knows", b.next());
                } else {
                    var v = graph.vertices(pair[(me / 2) % 2]);
                    if (v.hasNext()) v.next().remove();
                }
                graph.tx().commit();
            } catch (RuntimeException refused) {
                graph.tx().rollback();
            }
        }
    }

    @AfterAll
    static void theSavedVerticesSurvive() throws Exception {
        String closed = "closed";
        try {
            graph.close();
        } catch (RuntimeException e) {
            closed = "close() threw " + e.getClass().getSimpleName();
        }
        long saved;
        String reopenedAs = "";
        try {
            TinkerTransactionGraph reopened = open();
            saved = reopened.traversal().V().has("saved", true).count().next();
            reopened.tx().rollback();
        } catch (RuntimeException e) {
            saved = 0;
            reopenedAs = " (the file no longer loads: " + e.getMessage() + ")";
        }
        System.out.println("RESULT " + closed + "; file bytes=" + FILE.length() + "; saved vertices after reopening=" + saved + " of " + SAVED + reopenedAs);
        assertEquals(SAVED, saved, "vertices saved by the first session that the file still holds");
    }
}
