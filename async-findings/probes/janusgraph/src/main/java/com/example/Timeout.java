package com.example;

import java.util.concurrent.TimeUnit;
import org.apache.tinkerpop.gremlin.groovy.engine.GremlinExecutor;
import org.janusgraph.core.JanusGraph;
import org.janusgraph.core.JanusGraphTransaction;

/**
 * No async-test-lib. Gremlin Server's script executor with an evaluationTimeout, on the embedded graph: one request
 * runs longer than the timeout, then an unrelated transaction is tried.
 */
public final class Timeout {
    public static void main(String[] args) throws Exception {
        for (String backend : args.length > 0 ? args : new String[] {"berkeleyje", "inmemory"}) {
            try (JanusGraph g = Graphs.open(backend)) {
                JanusGraphTransaction tx = g.newTransaction();
                for (int i = 0; i < 2000; i++) tx.addVertex("name", "v" + i);
                tx.commit();
                int timeouts = 0;
                String after = "ok";
                try (GremlinExecutor executor = GremlinExecutor.build().evaluationTimeout(500).addPlugins("gremlin-groovy", java.util.Map.of())
                        .globalBindings(new org.apache.tinkerpop.gremlin.jsr223.ConcurrentBindings()).create()) {
                    executor.getScriptEngineManager().put("graph", g);
                    for (; timeouts < 20 && after.equals("ok"); ) {
                        try {
                            executor.eval("g = graph.traversal(); while (true) { g.V().values('name').toList(); g.tx().rollback() }").get(60, TimeUnit.SECONDS);
                        } catch (Exception e) {
                            timeouts++;
                            if (timeouts == 1) System.out.println("RESULT request ended with " + e.getCause());
                        }
                        Thread.sleep(1000);
                        JanusGraphTransaction t = null;
                        try {
                            t = g.newTransaction();
                            t.addVertex("name", "after" + timeouts);
                            t.commit();
                        } catch (Throwable e) {
                            Throwable c = e;
                            while (c.getCause() != null) c = c.getCause();
                            after = c.getClass().getName() + ": " + String.valueOf(c.getMessage()).replace('\n', ' ');
                            if (t != null && t.isOpen()) try { t.rollback(); } catch (Throwable ignored) { }
                        }
                    }
                }
                System.out.println("RESULT " + backend + " evaluationTimeout: after " + timeouts + " timed out requests, an unrelated commit: "
                        + after.substring(0, Math.min(250, after.length())));
            } catch (Throwable e) {
                System.out.println("RESULT " + backend + " evaluationTimeout: FAILED " + e);
                e.printStackTrace();
            }
        }
        System.exit(0);
    }
}
