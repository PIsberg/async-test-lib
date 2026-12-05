package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerTransactionGraph;

/**
 * Two threads, each in a loop: one transaction changes the indexed property of the thread's own vertex between "x" and
 * "y" and adds one new vertex that records the change. The threads never touch the same element. When a commit throws
 * something other than TransactionException both stop, and the two halves of that transaction are read from the thread
 * whose commit failed (after rollback()) and from another thread.
 */
public final class FailedCommit {
    public static void main(String[] args) throws Exception {
        for (int attempt = 1; attempt <= Integer.getInteger("attempts", 3); attempt++) {
            var g = TinkerTransactionGraph.open();
            g.createIndex("colour", Vertex.class);
            g.addVertex(T.id, 0, "colour", "x");
            g.addVertex(T.id, 1, "colour", "x");
            g.tx().commit();
            var pool = Executors.newFixedThreadPool(2);
            var stop = new AtomicBoolean();
            var failure = new ConcurrentLinkedQueue<String>();
            List<Future<?>> fs = new ArrayList<>();
            for (int t = 0; t < 2; t++) {
                int me = t;
                fs.add(pool.submit(() -> {
                    String committed = "x";
                    int record = 1000 + me;
                    long end = System.nanoTime() + Integer.getInteger("seconds", 60) * 1_000_000_000L;
                    while (!stop.get() && System.nanoTime() < end) {
                        String next = committed.equals("x") ? "y" : "x";
                        try {
                            g.vertices(me).next().property("colour", next);
                            record += 2;
                            g.addVertex(T.id, record, "changeTo", next);
                            g.tx().commit();
                            committed = next;
                        } catch (Exception e) {
                            stop.set(true);
                            Tx.rollback(g);
                            String mine = g.vertices(me).next().value("colour");
                            boolean mineRecord = g.vertices(record).hasNext();
                            g.tx().rollback();
                            failure.add("vertex " + me + "|" + committed + "|" + e.getClass().getSimpleName() + ": " + e.getMessage() + "|" + mine + "|" + mineRecord + "|" + record + "|" + next);
                        }
                    }
                    return null;
                }));
            }
            for (var f : fs) f.get(120, TimeUnit.SECONDS);
            pool.shutdown();
            if (failure.isEmpty()) {
                System.out.println("RESULT attempt " + attempt + ": no commit threw in " + Integer.getInteger("seconds", 60) + " s");
                continue;
            }
            String[] first = failure.peek().split("\\|");
            int id = Integer.parseInt(first[0].substring(7));
            String elsewhere = g.vertices(id).next().value("colour");
            g.tx().rollback();
            boolean theirRecord = g.vertices(Integer.parseInt(first[5])).hasNext();
            g.tx().rollback();
            var found = new ArrayList<>();
            g.traversal().V().has("colour", elsewhere).forEachRemaining(v -> found.add(v.id()));
            g.tx().rollback();
            System.out.println("RESULT attempt " + attempt + ": commit threw " + first[2]);
            System.out.println("RESULT    " + first[0] + ": value before " + first[1] + ", the failed transaction wrote " + first[6] + " and added vertex " + first[5]);
            System.out.println("RESULT    another thread reads: value " + elsewhere + ", new vertex present " + theirRecord + "; its lookup has('colour','" + elsewhere + "') finds the vertex " + found.contains(id));
            System.out.println("RESULT    the failing thread, after rollback(), reads: value " + first[3] + ", new vertex present " + first[4]);
        }
        System.exit(0);
    }
}
