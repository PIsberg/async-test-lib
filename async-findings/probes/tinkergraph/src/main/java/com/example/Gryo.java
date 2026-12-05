package com.example;

import java.nio.file.*;
import org.apache.commons.configuration2.BaseConfiguration;
import org.apache.tinkerpop.gremlin.structure.Graph;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerGraph;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerTransactionGraph;

/** Control for Saved: two vertices, no concurrency, saved with gryo, by the plain and by the transactional graph. */
public final class Gryo {
    public static void main(String[] args) throws Exception {
        for (boolean tx : new boolean[] {false, true}) {
            Path file = Files.createTempDirectory("tinker").resolve("graph.gryo");
            var config = new BaseConfiguration();
            config.setProperty("gremlin.tinkergraph.graphLocation", file.toString());
            config.setProperty("gremlin.tinkergraph.graphFormat", "gryo");
            Graph g = tx ? TinkerTransactionGraph.open(config) : TinkerGraph.open(config);
            g.addVertex(T.id, 1);
            g.addVertex(T.id, 2);
            if (tx) g.tx().commit();
            String closed = "returned";
            try {
                g.close();
            } catch (Exception e) {
                Throwable root = e;
                while (root.getCause() != null) root = root.getCause();
                closed = "threw " + root.getClass().getSimpleName() + ": " + root.getMessage();
            }
            System.out.println("RESULT " + (tx ? "TinkerTransactionGraph" : "TinkerGraph") + " gryo close() " + closed + "; file " + Files.size(file) + " bytes");
        }
        System.exit(0);
    }
}
