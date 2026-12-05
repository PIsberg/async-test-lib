package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.janusgraph.core.JanusGraph;
import org.janusgraph.core.JanusGraphTransaction;
import org.janusgraph.core.RelationType;

/**
 * No async-test-lib. One multi-threaded transaction, automatic schema creation (the default): every thread adds a
 * vertex with the same new property key, vertex label and edge label.
 */
public final class SharedSchema {
    static final int THREADS = Integer.getInteger("threads", 8);
    static final int ROUNDS = Integer.getInteger("rounds", 100);

    public static void main(String[] args) throws Exception {
        for (String backend : args.length > 0 ? args : new String[] {"berkeleyje", "inmemory"}) {
            try (JanusGraph g = Graphs.open(backend)) {
                ExecutorService pool = Executors.newFixedThreadPool(THREADS);
                Map<String, AtomicInteger> reasons = new ConcurrentHashMap<>();
                int bad = 0, roundsThrew = 0;
                List<String> examples = new ArrayList<>();
                String firstError = null;
                for (int r = 0; r < ROUNDS; r++) {
                    int round = r;
                    JanusGraphTransaction shared = g.newTransaction();
                    CyclicBarrier together = new CyclicBarrier(THREADS);
                    AtomicInteger ok = new AtomicInteger();
                    AtomicReference<String> error = new AtomicReference<>();
                    List<Future<?>> fs = new ArrayList<>();
                    for (int t = 0; t < THREADS; t++) {
                        fs.add(pool.submit(() -> {
                            try {
                                together.await(60, TimeUnit.SECONDS);
                                var a = shared.addVertex(org.apache.tinkerpop.gremlin.structure.T.label, "label" + round, "key" + round, "v");
                                a.addEdge("edge" + round, a);
                                ok.incrementAndGet();
                            } catch (Throwable e) {
                                reasons.computeIfAbsent(e.getClass().getSimpleName(), k -> new AtomicInteger()).incrementAndGet();
                                error.compareAndSet(null, String.valueOf(e));
                            }
                            return null;
                        }));
                    }
                    for (Future<?> f : fs) f.get(120, TimeUnit.SECONDS);
                    if (error.get() != null) {
                        roundsThrew++;
                        if (firstError == null) firstError = error.get();
                    }
                    String wrong = null;
                    try {
                        shared.commit();
                        JanusGraphTransaction tx = g.newTransaction();
                        long byKey = tx.traversal().V().has("key" + r, "v").count().next();
                        long byLabel = tx.traversal().V().hasLabel("label" + r).count().next();
                        long edges = tx.traversal().E().hasLabel("edge" + r).count().next();
                        tx.rollback();
                        if (byKey != ok.get() || byLabel != ok.get() || edges != ok.get()) {
                            wrong = "added=" + ok + " byKey=" + byKey + " byLabel=" + byLabel + " edges=" + edges;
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
                var m = g.openManagement();
                Map<String, Integer> names = new HashMap<>();
                for (var k : m.getRelationTypes(RelationType.class)) names.merge(k.name(), 1, Integer::sum);
                for (var k : m.getVertexLabels()) names.merge(k.name(), 1, Integer::sum);
                long dup = names.values().stream().filter(n -> n > 1).count();
                m.rollback();
                System.out.println("RESULT " + backend + " sharedTxAutoSchema: rounds=" + ROUNDS + " rounds with a throwing thread=" + roundsThrew
                        + " thrown=" + reasons + " wrong after commit=" + bad + " duplicate types=" + dup + " " + examples);
                System.out.println("RESULT first error: " + firstError);
            } catch (Throwable e) {
                System.out.println("RESULT " + backend + " sharedTxAutoSchema: FAILED " + e);
                e.printStackTrace();
            }
        }
        System.exit(0);
    }
}
