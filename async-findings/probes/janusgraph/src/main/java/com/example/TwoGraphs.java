package com.example;

import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.janusgraph.core.JanusGraph;
import org.janusgraph.core.JanusGraphFactory;
import org.janusgraph.core.JanusGraphTransaction;

/** No async-test-lib. Two graph instances of one JVM on one BerkeleyJE directory, which the docs say share the locks. */
public final class TwoGraphs {
    static final int THREADS = 8, ROUNDS = 200;

    public static void main(String[] args) throws Exception {
        String dir = Files.createTempDirectory("janus2").toString();
        System.setProperty("janus.dir", dir);
        JanusGraph a = Graphs.open("berkeleyje");
        JanusGraph b = JanusGraphFactory.build().set("storage.backend", "berkeleyje").set("storage.directory", dir).open();
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        Map<String, AtomicInteger> reasons = new ConcurrentHashMap<>();
        int bad = 0, commits = 0;
        List<String> examples = new ArrayList<>();
        for (int r = 0; r < ROUNDS; r++) {
            int round = r;
            CyclicBarrier together = new CyclicBarrier(THREADS);
            AtomicInteger ok = new AtomicInteger();
            List<Future<?>> fs = new ArrayList<>();
            for (int t = 0; t < THREADS; t++) {
                JanusGraph g = t % 2 == 0 ? a : b;
                fs.add(pool.submit(() -> {
                    JanusGraphTransaction tx = g.newTransaction();
                    try {
                        together.await(60, TimeUnit.SECONDS);
                        if (!tx.traversal().V().has("name", "u" + round).hasNext()) {
                            tx.addVertex("name", "u" + round);
                            tx.commit();
                            ok.incrementAndGet();
                        } else {
                            tx.rollback();
                        }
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
            JanusGraphTransaction tx = a.newTransaction();
            long n = tx.traversal().V().has("name", "u" + r).count().next();
            tx.rollback();
            if (n != 1) {
                bad++;
                if (examples.size() < 3) examples.add("round " + r + ": vertices=" + n + " commits=" + ok);
            }
        }
        System.out.println("RESULT two instances uniqueName: wrong rounds=" + bad + "/" + ROUNDS + " commits=" + commits + " refused=" + reasons + " " + examples);
        System.exit(0);
    }
}
