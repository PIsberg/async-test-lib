package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.tinkerpop.gremlin.structure.Direction;
import org.apache.tinkerpop.gremlin.structure.VertexProperty;
import org.janusgraph.core.JanusGraph;
import org.janusgraph.core.JanusGraphTransaction;

/**
 * No async-test-lib. THREADS threads use one multi-threaded transaction, as the transactions documentation allows,
 * then it commits once. We read the committed graph in a new transaction.
 */
public final class Shared {
    static final int THREADS = Integer.getInteger("threads", 8);
    static final int ROUNDS = Integer.getInteger("rounds", 200);

    interface Step {
        void run(JanusGraphTransaction tx, int round, int me) throws Exception;
    }

    interface Check {
        String run(JanusGraphTransaction tx, int round);
    }

    public static void main(String[] args) throws Exception {
        for (String backend : args.length > 0 ? args : new String[] {"berkeleyje", "inmemory"}) {
            // SINGLE cardinality: one value, whoever wins
            race(backend, "singleProperty", (tx, r, me) -> tx.addVertex("name", "s" + r),
                    (tx, r, me) -> tx.traversal().V().has("name", "s" + r).next().property("value", me),
                    (tx, r) -> {
                        long n = tx.traversal().V().has("name", "s" + r).properties("value").count().next();
                        return n == 1 ? null : "values=" + n;
                    });
            // the same, replacing a value the vertex already has from an earlier commit
            race(backend, "singleReplace", (tx, r, me) -> tx.addVertex("name", "t" + r, "value", -1),
                    (tx, r, me) -> tx.traversal().V().has("name", "t" + r).next().property("value", me),
                    (tx, r) -> {
                        long n = tx.traversal().V().has("name", "t" + r).properties("value").count().next();
                        return n == 1 ? null : "values=" + n;
                    });
            // unique index: only one thread may create the vertex
            race(backend, "uniqueName", null, (tx, r, me) -> tx.addVertex("name", "u" + r), (tx, r) -> {
                long n = tx.traversal().V().has("name", "u" + r).count().next();
                return n == 1 ? null : "vertices=" + n;
            });
            // ONE2ONE: only one spouse edge may leave p
            race(backend, "oneToOne", (tx, r, me) -> {
                tx.addVertex("name", "p" + r);
                for (int t = 0; t < THREADS; t++) tx.addVertex("name", "p" + r + "-" + t);
            }, (tx, r, me) -> tx.traversal().V().has("name", "p" + r).next()
                    .addEdge("spouse", tx.traversal().V().has("name", "p" + r + "-" + me).next()),
                    (tx, r) -> {
                        long n = tx.traversal().V().has("name", "p" + r).outE("spouse").count().next();
                        return n == 1 ? null : "edges=" + n;
                    });
            // nothing contends: every thread adds its own vertex and an edge to one hub
            race(backend, "ownWrites", (tx, r, me) -> tx.addVertex("name", "h" + r), (tx, r, me) -> {
                var v = tx.addVertex("name", "h" + r + "-" + me, "value", me);
                v.addEdge("knows", tx.traversal().V().has("name", "h" + r).next());
            }, (tx, r) -> {
                long edges = tx.traversal().V().has("name", "h" + r).inE("knows").count().next();
                long found = 0;
                for (int t = 0; t < THREADS; t++) found += tx.traversal().V().has("name", "h" + r + "-" + t).count().next();
                return edges == THREADS && found == THREADS ? null : "edges=" + edges + " byName=" + found;
            });
        }
        System.exit(0);
    }

    static void race(String backend, String name, Step setup, Step step, Check check) throws Exception {
        if (!name.matches(".*" + System.getProperty("only", "") + ".*")) return;
        long start = System.currentTimeMillis();
        JanusGraph g = Graphs.open(backend);
        try {
            ExecutorService pool = Executors.newFixedThreadPool(THREADS);
            Map<String, AtomicInteger> reasons = new ConcurrentHashMap<>();
            int bad = 0;
            List<String> examples = new ArrayList<>();
            for (int r = 0; r < ROUNDS; r++) {
                int round = r;
                if (setup != null) {
                    JanusGraphTransaction tx = g.newTransaction();
                    setup.run(tx, r, -1);
                    tx.commit();
                }
                JanusGraphTransaction shared = g.newTransaction();
                CyclicBarrier together = new CyclicBarrier(THREADS);
                List<Future<?>> fs = new ArrayList<>();
                for (int t = 0; t < THREADS; t++) {
                    int me = t;
                    fs.add(pool.submit(() -> {
                        try {
                            together.await(60, TimeUnit.SECONDS);
                            step.run(shared, round, me);
                        } catch (Throwable e) {
                            reasons.computeIfAbsent(e.getClass().getSimpleName(), k -> new AtomicInteger()).incrementAndGet();
                        }
                        return null;
                    }));
                }
                for (Future<?> f : fs) f.get(120, TimeUnit.SECONDS);
                String wrong;
                try {
                    shared.commit();
                    JanusGraphTransaction tx = g.newTransaction();
                    try {
                        wrong = check.run(tx, r);
                    } finally {
                        tx.rollback();
                    }
                } catch (Throwable e) {
                    wrong = "commit or read threw " + e;
                    if (shared.isOpen()) shared.rollback();
                }
                if (wrong != null) {
                    bad++;
                    if (examples.size() < 3) examples.add("round " + r + ": " + wrong);
                }
            }
            pool.shutdown();
            System.out.println("RESULT " + backend + " " + name + ": wrong rounds=" + bad + "/" + ROUNDS + " thrown=" + reasons + " "
                    + (System.currentTimeMillis() - start) + "ms " + examples);
        } catch (Throwable e) {
            System.out.println("RESULT " + backend + " " + name + ": FAILED " + e);
            e.printStackTrace();
        } finally {
            g.close();
        }
    }
}
