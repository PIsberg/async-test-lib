package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.*;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerTransactionGraph;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import se.deversity.asynctest.AfterEachInvocation;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * Half of 8 threads add an edge a->b for each of 100 pairs of vertices while the other half remove a or b. After every
 * round each edge that exists must have both of its vertices.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class EdgeProbeTest {
    static final int THREADS = 8;
    static final int PAIRS = 100;
    static final TinkerTransactionGraph graph = TinkerTransactionGraph.open();
    static final AtomicInteger slots = new AtomicInteger();
    static final AtomicInteger ids = new AtomicInteger();
    static final int[][] pairs = new int[PAIRS][];
    static long edges, dangling;

    @AfterAll
    static void close() {
        graph.close();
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

    @Order(1)
    @AsyncTest(threads = THREADS, invocations = 200, timeoutMs = 120_000)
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

    @AfterEachInvocation
    void everyEdgeHasBothVertices() {
        for (var it = graph.edges(); it.hasNext(); ) {
            Edge e = it.next();
            edges++;
            if (e.outVertex() == null || e.inVertex() == null) dangling++;
        }
        graph.tx().rollback();
        // empty the graph for the next round; a dangling edge goes with this
        graph.edges().forEachRemaining(Edge::remove);
        graph.vertices().forEachRemaining(v -> v.remove());
        graph.tx().commit();
    }

    @Order(2)
    @Test
    void noEdgeWasLeftWithoutAVertex() {
        System.out.println("RESULT edge probe: edges checked=" + edges + " with a missing vertex=" + dangling);
        assertEquals(0, dangling);
    }
}
