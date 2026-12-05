package com.example;

import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.janusgraph.core.Cardinality;
import org.janusgraph.core.JanusGraph;
import org.janusgraph.core.JanusGraphTransaction;
import org.janusgraph.core.PropertyKey;
import org.janusgraph.core.schema.SchemaAction;
import org.janusgraph.core.schema.SchemaStatus;
import org.janusgraph.graphdb.database.management.ManagementSystem;

/**
 * No async-test-lib. The documented way to add a composite index to a key that already has data (build, wait for
 * REGISTERED, REINDEX, wait for ENABLED) while WRITERS threads keep adding vertices. Afterwards every vertex must be
 * found through the index.
 */
public final class Reindex {
    static final int WRITERS = Integer.getInteger("writers", 4);

    public static void main(String[] args) throws Exception {
        for (String backend : args.length > 0 ? args : new String[] {"berkeleyje", "inmemory"}) {
            try (JanusGraph g = Graphs.open(backend)) {
                var m = g.openManagement();
                m.makePropertyKey("age").dataType(Integer.class).cardinality(Cardinality.SINGLE).make();
                m.commit();
                Set<Integer> committed = ConcurrentHashMap.newKeySet();
                AtomicInteger next = new AtomicInteger();
                AtomicBoolean stop = new AtomicBoolean();
                LongAdder failed = new LongAdder();
                for (int i = 0; i < 2000; i++) {
                    JanusGraphTransaction tx = g.newTransaction();
                    int n = next.getAndIncrement();
                    tx.addVertex("age", n);
                    tx.commit();
                    committed.add(n);
                }
                Thread[] writers = new Thread[WRITERS];
                for (int w = 0; w < WRITERS; w++) {
                    writers[w] = new Thread(() -> {
                        while (!stop.get() && next.get() < 20000) {
                            JanusGraphTransaction tx = g.newTransaction();
                            try {
                                int n = next.getAndIncrement();
                                tx.addVertex("age", n);
                                Thread.sleep(2);
                                tx.commit();
                                committed.add(n);
                            } catch (Throwable e) {
                                failed.increment();
                                if (tx.isOpen()) tx.rollback();
                            }
                        }
                    });
                    writers[w].start();
                }
                g.tx().rollback();
                m = g.openManagement();
                PropertyKey age = m.getPropertyKey("age");
                m.buildIndex("byAge", Vertex.class).addKey(age).buildCompositeIndex();
                m.commit();
                var registered = ManagementSystem.awaitGraphIndexStatus(g, "byAge").status(SchemaStatus.REGISTERED, SchemaStatus.ENABLED)
                        .timeout(120, ChronoUnit.SECONDS).call();
                m = g.openManagement();
                var index = m.getGraphIndex("byAge");
                if (index.getIndexStatus(m.getPropertyKey("age")) == SchemaStatus.REGISTERED) {
                    m.updateIndex(index, SchemaAction.REINDEX).get();
                }
                m.commit();
                var enabled = ManagementSystem.awaitGraphIndexStatus(g, "byAge").status(SchemaStatus.ENABLED)
                        .timeout(120, ChronoUnit.SECONDS).call();
                Thread.sleep(1000);
                stop.set(true);
                for (Thread w : writers) w.join();
                JanusGraphTransaction tx = g.newTransaction();
                List<Integer> missing = new ArrayList<>();
                for (int n : new TreeSet<>(committed)) {
                    if (!tx.traversal().V().has("age", n).hasNext()) missing.add(n);
                }
                long scan = tx.traversal().V().hasLabel("vertex").count().next();
                tx.rollback();
                System.out.println("RESULT " + backend + " reindex: registered=" + registered.getSucceeded() + " enabled=" + enabled.getSucceeded()
                        + " committed=" + committed.size() + " by scan=" + scan + " not found through the index=" + missing.size()
                        + " " + missing.subList(0, Math.min(10, missing.size())) + " writer failures=" + failed);
            } catch (Throwable e) {
                System.out.println("RESULT " + backend + " reindex: FAILED " + e);
                e.printStackTrace();
            }
        }
        System.exit(0);
    }
}
