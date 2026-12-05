package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.janusgraph.core.JanusGraph;
import org.janusgraph.core.JanusGraphTransaction;

/** No async-test-lib. THREADS transactions race on each constraint; we count what is in the graph afterwards. */
public final class Race {
    static final int THREADS = Integer.getInteger("threads", 8);
    static final int ROUNDS = Integer.getInteger("rounds", 50);

    interface Step {
        void run(JanusGraphTransaction tx, int round, int me) throws Exception;
    }

    interface Check {
        /** @return null when the round is consistent */
        String run(JanusGraphTransaction tx, int round, int committed);
    }

    public static void main(String[] args) throws Exception {
        for (String backend : args.length > 0 ? args : new String[] {"berkeleyje", "inmemory"}) {
            race(backend, "uniqueName", null, (tx, r, me) -> {
                if (!tx.traversal().V().has("name", "u" + r).hasNext()) tx.addVertex("name", "u" + r);
            }, (tx, r, ok) -> {
                long n = tx.traversal().V().has("name", "u" + r).count().next();
                return n == 1 ? null : "vertices=" + n;
            });
            race(backend, "counter", (tx, r, me) -> tx.addVertex("name", "c" + r, "value", 0), (tx, r, me) -> {
                var v = tx.traversal().V().has("name", "c" + r).next();
                v.property("value", (int) v.value("value") + 1);
            }, (tx, r, ok) -> {
                int n = tx.traversal().V().has("name", "c" + r).next().value("value");
                return n == ok ? null : "value=" + n + " commits=" + ok;
            });
            race(backend, "oneToOne", (tx, r, me) -> {
                tx.addVertex("name", "p" + r);
                for (int t = 0; t < THREADS; t++) tx.addVertex("name", "p" + r + "-" + t);
            }, (tx, r, me) -> {
                var a = tx.traversal().V().has("name", "p" + r).next();
                if (!a.edges(org.apache.tinkerpop.gremlin.structure.Direction.OUT, "spouse").hasNext()) {
                    a.addEdge("spouse", tx.traversal().V().has("name", "p" + r + "-" + me).next());
                }
            }, (tx, r, ok) -> {
                long n = tx.traversal().V().has("name", "p" + r).outE("spouse").count().next();
                return n == 1 ? null : "edges=" + n;
            });
            race(backend, "indexVsData", (tx, r, me) -> tx.addVertex("name", "i" + r, "tag", "t" + r + "-start"), (tx, r, me) -> {
                var v = tx.traversal().V().has("name", "i" + r).next();
                v.property("tag", "t" + r + "-" + me);
            }, (tx, r, ok) -> {
                String actual = tx.traversal().V().has("name", "i" + r).next().value("tag");
                StringBuilder wrong = new StringBuilder();
                List<String> all = new ArrayList<>(List.of("start"));
                for (int t = 0; t < THREADS; t++) all.add("" + t);
                for (String s : all) {
                    String tag = "t" + r + "-" + s;
                    long n = tx.traversal().V().has("tag", tag).count().next();
                    if (n != (tag.equals(actual) ? 1 : 0)) wrong.append(" index[").append(s).append("]=").append(n);
                }
                return wrong.length() == 0 ? null : "actual=" + actual.substring(actual.indexOf('-') + 1) + wrong;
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
            int bad = 0, commits = 0;
            List<String> examples = new ArrayList<>();
            for (int r = 0; r < ROUNDS; r++) {
                int round = r;
                if (setup != null) {
                    JanusGraphTransaction tx = g.newTransaction();
                    setup.run(tx, r, -1);
                    tx.commit();
                }
                CyclicBarrier together = new CyclicBarrier(THREADS);
                AtomicInteger ok = new AtomicInteger();
                List<Future<?>> fs = new ArrayList<>();
                for (int t = 0; t < THREADS; t++) {
                    int me = t;
                    fs.add(pool.submit(() -> {
                        JanusGraphTransaction tx = g.newTransaction();
                        try {
                            together.await(60, TimeUnit.SECONDS);
                            step.run(tx, round, me);
                            boolean wrote = tx.hasModifications();
                            tx.commit();
                            if (wrote) ok.incrementAndGet();
                        } catch (Throwable e) {
                            Throwable c = e;
                            while (c.getCause() != null) c = c.getCause();
                            reasons.computeIfAbsent(c.getClass().getSimpleName(), k -> new AtomicInteger()).incrementAndGet();
                            if (tx.isOpen()) tx.rollback();
                        }
                        return null;
                    }));
                }
                for (Future<?> f : fs) f.get(120, TimeUnit.SECONDS);
                commits += ok.get();
                JanusGraphTransaction tx = g.newTransaction();
                try {
                    String wrong = check.run(tx, r, ok.get());
                    if (wrong != null) {
                        bad++;
                        if (examples.size() < 3) examples.add("round " + r + ": " + wrong + " (commits " + ok.get() + ")");
                    }
                } finally {
                    tx.rollback();
                }
            }
            pool.shutdown();
            System.out.println("RESULT " + backend + " " + name + ": wrong rounds=" + bad + "/" + ROUNDS + " commits=" + commits
                    + " refused=" + reasons + " " + (System.currentTimeMillis() - start) + "ms " + examples);
        } catch (Throwable e) {
            System.out.println("RESULT " + backend + " " + name + ": FAILED " + e);
            e.printStackTrace();
        } finally {
            g.close();
        }
    }
}
