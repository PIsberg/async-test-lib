package com.example.regressions.janusgraph;

// caught-by #1927: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.janusgraph.core.JanusGraph;
import org.janusgraph.core.JanusGraphFactory;
import org.janusgraph.core.JanusGraphTransaction;
import org.janusgraph.core.SchemaViolationException;
import org.janusgraph.core.schema.JanusGraphManagement;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.janusgraph.Runs.causeChain;
import static com.example.regressions.janusgraph.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JanusGraph 1.2.0, in-memory backend: in one multi-threaded transaction with automatic schema
 * creation (the default), threads that use a new name at once throw
 * {@code SchemaViolationException} on the internal key {@code ~T$SchemaName}, and a commit can then
 * hold vertices from calls that threw (async-findings report 85, defect 2, #1927; upstream
 * discussion #3470, unanswered). {@code StandardJanusGraphTx.getOrCreateVertexLabel},
 * {@code getOrCreatePropertyKey} and {@code getOrCreateEdgeLabel} look the name up and create it
 * when absent with nothing held between the two; the report saw 650 to 700 of 800 calls throw, and
 * 42 to 65 of 100 in-memory rounds commit more vertices than calls returned.
 *
 * <p>Each round, 8 workers share one transaction from {@code graph.newTransaction()}, as the
 * documentation's "Multi-Threaded Transactions" section allows, and each adds a vertex with the
 * round's new vertex label and property key and a self-edge with its new edge label, worker k
 * starting k times 0.1 ms after the round lines up (unstaggered, 17 of 200 rounds committed a stray
 * vertex on the machine this was written on; staggered, 52 of 100). The
 * invariants: no call throws, and the committed graph holds one vertex per call that returned. The
 * twin defines the round's three names in a management transaction first, the explicit schema the
 * documentation recommends, and must pass both.
 */
class ThreadedTransactionSchemaTest {

    private static final int THREADS = 8;
    private static final int ROUNDS = 50;
    /** Worker k of a round starts k times this late: 8 workers at once mostly fail on the same name. */
    private static final long STAGGER_NANOS = 100_000;

    private JanusGraph graph;

    @BeforeEach
    void open() {
        graph = JanusGraphFactory.build().set("storage.backend", "inmemory").open();
    }

    @AfterEach
    void close() {
        graph.close();
    }

    private static final class Round {
        final JanusGraphTransaction tx;
        final AtomicInteger returned = new AtomicInteger();

        Round(JanusGraphTransaction tx) {
            this.tx = tx;
        }
    }

    private Round round(int index, boolean defineSchema) {
        if (defineSchema) {
            JanusGraphManagement m = graph.openManagement();
            m.makeVertexLabel("label" + index).make();
            m.makePropertyKey("key" + index).dataType(String.class).make();
            m.makeEdgeLabel("edge" + index).make();
            m.commit();
        }
        return new Round(graph.newTransaction());
    }

    /**
     * @param keepGoing catch the exception and check the commit, instead of letting it fail the run
     */
    private void run(boolean defineSchema, boolean keepGoing) throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        Map<Integer, Round> rounds = new ConcurrentHashMap<>();
        Usefulness.run(config(THREADS, ROUNDS).build(), () -> {
            int body = bodies.getAndIncrement();
            int index = body / THREADS;
            Round round = rounds.computeIfAbsent(index, i -> round(i, defineSchema));
            Usefulness.meet();
            for (long until = System.nanoTime() + (body % THREADS) * STAGGER_NANOS; System.nanoTime() < until; ) {
                Thread.onSpinWait();
            }
            try {
                Vertex v = round.tx.addVertex(T.label, "label" + index, "key" + index, "v");
                v.addEdge("edge" + index, v);
                round.returned.incrementAndGet();
            } catch (SchemaViolationException e) {
                if (!keepGoing) {
                    throw e;
                }
            }
            Usefulness.meet();
            if (body % THREADS == 0) {
                round.tx.commit();
                JanusGraphTransaction read = graph.newTransaction();
                try {
                    long committed = read.traversal().V().hasLabel("label" + index).count().next();
                    if (committed != round.returned.get()) {
                        throw new AssertionError("round " + index + " committed " + committed
                                + " vertices labelled label" + index + " for " + round.returned.get()
                                + " calls that returned");
                    }
                } finally {
                    read.rollback();
                }
            }
        });
    }

    @Test
    @Tag("async-finding-1927")
    void firstUseOfANameInAThreadedTransactionThrows() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false, false));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("SchemaViolationException") && chain.contains("~T$SchemaName"), chain);
    }

    @Test
    @Tag("async-finding-1927")
    void aThreadedTransactionCommitsVerticesFromCallsThatThrew() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false, true));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("vertices labelled") && chain.contains("calls that returned"), chain);
    }

    @Test
    void namesDefinedBeforehandKeepEveryCallAndCommitWhole() throws Throwable {
        run(true, false);
    }
}
