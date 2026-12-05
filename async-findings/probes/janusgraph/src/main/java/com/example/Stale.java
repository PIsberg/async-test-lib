package com.example;

import java.util.concurrent.atomic.*;
import org.janusgraph.core.JanusGraph;
import org.janusgraph.core.JanusGraphTransaction;

/**
 * No async-test-lib. One writer, READERS readers, every read in a fresh transaction. After the writer's commit has
 * returned and SETTLE ms have passed, a fresh transaction must see what was written. Run with the database cache on:
 * -Djanus=cache.db-cache=true,cache.db-cache-time=0
 */
public final class Stale {
    static final int READERS = Integer.getInteger("readers", 8);
    static final int WRITES = Integer.getInteger("writes", 200);
    static final int SETTLE = Integer.getInteger("settle", 300);

    public static void main(String[] args) throws Exception {
        for (String backend : args.length > 0 ? args : new String[] {"berkeleyje", "inmemory"}) {
            try (JanusGraph g = Graphs.open(backend)) {
                JanusGraphTransaction tx = g.newTransaction();
                tx.addVertex("name", "x", "value", 0);
                tx.addVertex("name", "hub");
                tx.commit();
                AtomicBoolean stop = new AtomicBoolean();
                LongAdder reads = new LongAdder(), failed = new LongAdder();
                Thread[] readers = new Thread[READERS];
                for (int i = 0; i < READERS; i++) {
                    readers[i] = new Thread(() -> {
                        while (!stop.get()) {
                            JanusGraphTransaction t = g.newTransaction();
                            try {
                                t.traversal().V().has("name", "x").values("value").toList();
                                t.traversal().V().has("name", "hub").out("knows").count().next();
                                t.traversal().V().has("tag", "t").count().next();
                                reads.increment();
                            } catch (Throwable e) {
                                failed.increment();
                            } finally {
                                t.rollback();
                            }
                        }
                    });
                    readers[i].start();
                }
                int staleValue = 0, staleEdges = 0, staleIndex = 0, writerFailed = 0, edges = 0;
                String first = "";
                for (int w = 1; w <= WRITES; w++) {
                    try {
                        tx = g.newTransaction();
                        tx.traversal().V().has("name", "x").next().property("value", w);
                        var n = tx.addVertex("tag", "t");
                        tx.traversal().V().has("name", "hub").next().addEdge("knows", n);
                        tx.commit();
                        edges++;
                    } catch (Throwable e) {
                        writerFailed++;
                        if (tx.isOpen()) tx.rollback();
                        continue;
                    }
                    Thread.sleep(SETTLE);
                    JanusGraphTransaction t = g.newTransaction();
                    int seen = (Integer) t.traversal().V().has("name", "x").values("value").next();
                    long seenEdges = t.traversal().V().has("name", "hub").out("knows").count().next();
                    long seenIndex = t.traversal().V().has("tag", "t").count().next();
                    t.rollback();
                    if (seen != w) staleValue++;
                    if (seenEdges != edges) staleEdges++;
                    if (seenIndex != edges) staleIndex++;
                    if ((seen != w || seenEdges != edges || seenIndex != edges) && first.isEmpty()) {
                        first = "write " + w + ": value=" + seen + " edges=" + seenEdges + "/" + edges + " index=" + seenIndex + "/" + edges;
                    }
                }
                stop.set(true);
                for (Thread r : readers) r.join();
                Thread.sleep(2000);
                JanusGraphTransaction t = g.newTransaction();
                String atEnd = "value=" + t.traversal().V().has("name", "x").values("value").next() + " edges="
                        + t.traversal().V().has("name", "hub").out("knows").count().next() + " index="
                        + t.traversal().V().has("tag", "t").count().next() + " expected value~" + WRITES + " edges=" + edges;
                t.rollback();
                System.out.println("RESULT " + backend + " cache=" + System.getProperty("janus", "off") + ": writes=" + edges
                        + " writerFailed=" + writerFailed + " stale value/edges/index=" + staleValue + "/" + staleEdges + "/" + staleIndex
                        + " reads=" + reads + " readFailed=" + failed + " first[" + first + "] atEnd[" + atEnd + "]");
            }
        }
        System.exit(0);
    }
}
