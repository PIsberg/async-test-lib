package com.example;

import java.util.concurrent.*;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerTransactionGraph;

/**
 * No race: the steps happen one after the other. Thread 1 reads vertices a and b in its transaction. Thread 2 removes
 * one of them and commits. Thread 1 then adds an edge from a to b and commits.
 */
public final class Dangling {
    public static void main(String[] args) throws Exception {
        var other = Executors.newSingleThreadExecutor();
        for (int removed = 1; removed <= 2; removed++) {
            var g = TinkerTransactionGraph.open();
            g.addVertex(T.id, 1, "name", "a");
            g.addVertex(T.id, 2, "name", "b");
            g.tx().commit();

            Vertex a = g.vertices(1).next();
            Vertex b = g.vertices(2).next();
            int victim = removed;
            other.submit(() -> {
                g.vertices(victim).next().remove();
                g.tx().commit();
                return null;
            }).get(10, TimeUnit.SECONDS);

            String outcome;
            try {
                a.addEdge("knows", b, T.id, 10);
                g.tx().commit();
                outcome = "addEdge and commit returned";
            } catch (Exception e) {
                outcome = "refused: " + e.getClass().getSimpleName() + ": " + e.getMessage();
                Tx.rollback(g);
            }
            System.out.println("RESULT vertex " + (victim == 1 ? "a (out)" : "b (in)") + " removed and committed by another thread: " + outcome);
            String after = other.submit(() -> {
                var edges = g.edges(10);
                String s = "no edge";
                if (edges.hasNext()) {
                    var e = edges.next();
                    s = "edge 10 exists, out vertex " + (e.outVertex() == null ? "MISSING" : "present") + ", in vertex " + (e.inVertex() == null ? "MISSING" : "present");
                }
                s += "; vertices " + g.getVerticesCount() + ", edges " + g.getEdgesCount();
                try {
                    s += "; g.E().outV().count()=" + g.traversal().E().outV().count().next() + " inV().count()=" + g.traversal().E().inV().count().next();
                } catch (Exception e) {
                    s += "; traversal threw " + e.getClass().getSimpleName() + ": " + e.getMessage();
                }
                try {
                    s += "; g.E().outV().toList()=" + g.traversal().E().outV().toList();
                    s += "; g.E().outV().values('name').toList()=" + g.traversal().E().outV().values("name").toList();
                    s += "; inV=" + g.traversal().E().inV().values("name").toList();
                } catch (Exception e) {
                    s += "; traversal threw " + e.getClass().getSimpleName();
                }
                g.tx().rollback();
                try {
                    var es = g.edges(10);
                    if (es.hasNext()) es.next().remove();
                    g.tx().commit();
                    s += "; removing the edge: ok, edges left " + g.getEdgesCount();
                } catch (Exception e) {
                    s += "; removing the edge threw " + e.getClass().getSimpleName() + ": " + e.getMessage();
                    Tx.rollback(g);
                }
                return s;
            }).get(10, TimeUnit.SECONDS);
            System.out.println("RESULT    afterwards: " + after);
        }
        System.exit(0);
    }
}
