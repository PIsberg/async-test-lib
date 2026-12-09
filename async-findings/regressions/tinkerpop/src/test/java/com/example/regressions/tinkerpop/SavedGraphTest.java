package com.example.regressions.tinkerpop;

// caught-by #1931: INVARIANT

import org.apache.commons.configuration2.BaseConfiguration;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerTransactionGraph;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.tinkerpop.Runs.causeChain;
import static com.example.regressions.tinkerpop.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache TinkerPop 3.8.3 {@code TinkerTransactionGraph}: closing a graph with a
 * {@code graphLocation} that holds the dangling edge of {@link DanglingEdgeTest} throws and leaves
 * the file it saved before empty (async-findings report 88, defect 2, #1931).
 * {@code AbstractTinkerGraph.saveGraph} deletes the old file before it writes the new one, so any
 * failure in between loses it. The report saw 100 saved vertices become a 0-byte GraphSON file.
 *
 * <p>Each round saves 100 vertices to a file of its own and opens it again; then two workers do
 * the steps of {@link DanglingEdgeTest} with vertex b removed, and the graph is closed and opened
 * once more. It must hold the 99 vertices that were not removed. The twin removes nothing.
 */
class SavedGraphTest {

    private static final int VERTICES = 100;

    @TempDir
    Path dir;

    private BaseConfiguration configuration(int round) {
        BaseConfiguration config = new BaseConfiguration();
        config.setProperty("gremlin.tinkergraph.graphLocation", dir.resolve("graph-" + round + ".json").toString());
        config.setProperty("gremlin.tinkergraph.graphFormat", "graphson");
        return config;
    }

    private TinkerTransactionGraph saved(int round) {
        TinkerTransactionGraph first = TinkerTransactionGraph.open(configuration(round));
        for (int i = 1; i <= VERTICES; i++) {
            first.addVertex(T.id, i, "name", "v" + i);
        }
        first.tx().commit();
        try {
            first.close();
        } catch (Exception e) {
            throw new IllegalStateException("the first session could not save", e);
        }
        return TinkerTransactionGraph.open(configuration(round));
    }

    private void run(boolean removeB) throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        Map<Integer, TinkerTransactionGraph> graphs = new ConcurrentHashMap<>();
        AsyncTestRunner.run(config(2, 10).build(), () -> {
            int body = bodies.getAndIncrement();
            int round = body / 2;
            boolean adder = body % 2 == 0;
            TinkerTransactionGraph g = graphs.computeIfAbsent(round, this::saved);
            Vertex a = null;
            Vertex b = null;
            AsyncTestContext.rendezvous();
            if (adder) {
                a = g.vertices(1).next();
                b = g.vertices(2).next();
            }
            AsyncTestContext.rendezvous();
            if (!adder) {
                if (removeB) {
                    g.vertices(2).next().remove();
                }
                g.tx().commit();
            }
            AsyncTestContext.rendezvous();
            if (adder) {
                a.addEdge("knows", b, T.id, 1000);
                g.tx().commit();
                String closed = "returned";
                try {
                    g.close();
                } catch (Exception e) {
                    closed = "threw " + e.getClass().getSimpleName();
                }
                long bytes = Files.size(dir.resolve("graph-" + round + ".json"));
                long expected = removeB ? VERTICES - 1 : VERTICES;
                long found;
                try (TinkerTransactionGraph again = TinkerTransactionGraph.open(configuration(round))) {
                    found = again.getVerticesCount();
                } catch (Exception e) {
                    found = -1;
                }
                if (found != expected) {
                    throw new AssertionError("the saved graph lost its vertices: close() " + closed + ", the file holds "
                            + bytes + " bytes and " + found + " of " + expected + " vertices");
                }
            }
        });
    }

    @Test
    void closingAGraphWithADanglingEdgeEmptiesItsSavedFile() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(true));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("the saved graph lost its vertices: close() threw") && chain.contains("holds 0 bytes"), chain);
    }

    @Test
    void closingAGraphWithEveryEdgeWholeKeepsItsSavedFile() throws Throwable {
        run(false);
    }
}
