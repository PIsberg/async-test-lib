package com.example;

import org.janusgraph.core.JanusGraph;
import org.janusgraph.core.JanusGraphFactory;

/** Opens the directory an interrupted run left behind, in a new JVM. */
public final class Reopen {
    public static void main(String[] args) throws Exception {
        try (JanusGraph g = JanusGraphFactory.build().set("storage.backend", "berkeleyje").set("storage.directory", args[0]).open()) {
            var tx = g.newTransaction();
            long n = tx.traversal().V().count().next();
            tx.addVertex("name", "newProcess" + System.nanoTime());
            tx.commit();
            System.out.println("RESULT new JVM: vertices=" + n + ", a new commit works");
        }
        System.exit(0);
    }
}
