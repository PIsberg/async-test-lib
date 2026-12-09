package com.example.regressions.tinkerpop;

// caught-by #1930: INVARIANT

import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerTransactionGraph;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.tinkerpop.Runs.causeChain;
import static com.example.regressions.tinkerpop.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache TinkerPop 3.8.3 {@code TinkerTransactionGraph}: {@code addEdge} to a vertex that another
 * transaction has removed and committed returns, and so does {@code commit()}, so the graph holds
 * an edge without that vertex (async-findings report 88, defect 1, #1930). The graph documents
 * optimistic locking that refuses such a write with a {@code TransactionException}.
 * {@code TinkerTransactionGraph.addEdge} has no check after {@code touch} finds the vertex gone.
 *
 * <p>Two workers per round on a graph of their own, ordered by rendezvous: one reads vertices a
 * and b in its transaction, the other removes a and commits, the first adds the edge a to b and
 * commits. Afterwards every edge must have both of its vertices. The twin removes a third vertex
 * instead, which the edge does not touch.
 */
class DanglingEdgeTest {

    private static final int A = 1;
    private static final int B = 2;
    private static final int UNRELATED = 3;

    private static TinkerTransactionGraph newGraph(int round) {
        TinkerTransactionGraph g = TinkerTransactionGraph.open();
        g.addVertex(T.id, A, "name", "a");
        g.addVertex(T.id, B, "name", "b");
        g.addVertex(T.id, UNRELATED, "name", "c");
        g.tx().commit();
        return g;
    }

    private static void run(int removed) throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        Map<Integer, TinkerTransactionGraph> graphs = new ConcurrentHashMap<>();
        AsyncTestRunner.run(config(2, 20).build(), () -> {
            int body = bodies.getAndIncrement();
            boolean adder = body % 2 == 0;
            TinkerTransactionGraph g = graphs.computeIfAbsent(body / 2, DanglingEdgeTest::newGraph);
            Vertex a = null;
            Vertex b = null;
            AsyncTestContext.rendezvous();
            if (adder) {
                a = g.vertices(A).next();
                b = g.vertices(B).next();
            }
            AsyncTestContext.rendezvous(); // the adder's transaction has read both ends
            if (!adder) {
                g.vertices(removed).next().remove();
                g.tx().commit();
            }
            AsyncTestContext.rendezvous(); // the removal is committed
            if (adder) {
                try {
                    a.addEdge("knows", b);
                    g.tx().commit();
                } catch (RuntimeException refused) {
                    if (g.tx().isOpen()) {
                        g.tx().rollback();
                    }
                }
                try {
                    int edges = 0;
                    for (Iterator<Edge> it = g.edges(); it.hasNext(); edges++) {
                        Edge e = it.next();
                        if (e.outVertex() == null || e.inVertex() == null) {
                            throw new AssertionError("a committed edge has no " + (e.outVertex() == null ? "out" : "in")
                                    + " vertex in round " + body / 2);
                        }
                    }
                    if (removed == UNRELATED && edges != 1) {
                        throw new AssertionError("the twin's edge a to b was not committed in round " + body / 2);
                    }
                } finally {
                    g.tx().rollback();
                    g.close();
                }
            }
        });
    }

    @Test
    void anEdgeToAVertexRemovedByAnotherTransactionIsCommittedWithoutIt() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(A));
        assertTrue(causeChain(thrown).contains("a committed edge has no out vertex"), causeChain(thrown));
    }

    @Test
    void removingAVertexTheEdgeDoesNotTouchLeavesEveryEdgeWhole() throws Throwable {
        run(UNRELATED);
    }
}
