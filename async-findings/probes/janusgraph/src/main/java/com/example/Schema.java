package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.janusgraph.core.JanusGraph;
import org.janusgraph.core.JanusGraphTransaction;

/**
 * No async-test-lib. Automatic schema creation, the default: THREADS transactions use the same new property key,
 * edge label and vertex label at once. Every commit that returned must be readable and each type must exist once.
 */
public final class Schema {
    static final int THREADS = Integer.getInteger("threads", 8);
    static final int ROUNDS = Integer.getInteger("rounds", 100);

    public static void main(String[] args) throws Exception {
        for (String backend : args.length > 0 ? args : new String[] {"berkeleyje", "inmemory"}) {
            try (JanusGraph g = Graphs.open(backend)) {
                ExecutorService pool = Executors.newFixedThreadPool(THREADS);
                Map<String, AtomicInteger> reasons = new ConcurrentHashMap<>();
                int lost = 0, duplicate = 0, commits = 0;
                List<String> examples = new ArrayList<>();
                for (int r = 0; r < ROUNDS; r++) {
                    int round = r;
                    CyclicBarrier together = new CyclicBarrier(THREADS);
                    AtomicInteger ok = new AtomicInteger();
                    List<Future<?>> fs = new ArrayList<>();
                    for (int t = 0; t < THREADS; t++) {
                        fs.add(pool.submit(() -> {
                            JanusGraphTransaction tx = g.newTransaction();
                            try {
                                together.await(60, TimeUnit.SECONDS);
                                var a = tx.addVertex(org.apache.tinkerpop.gremlin.structure.T.label, "label" + round, "key" + round, "v");
                                var b = tx.addVertex();
                                a.addEdge("edge" + round, b);
                                tx.commit();
                                ok.incrementAndGet();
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
                    long byKey = tx.traversal().V().has("key" + r, "v").count().next();
                    long byLabel = tx.traversal().V().hasLabel("label" + r).count().next();
                    long edges = tx.traversal().E().hasLabel("edge" + r).count().next();
                    tx.rollback();
                    if (byKey != ok.get() || byLabel != ok.get() || edges != ok.get()) {
                        lost++;
                        if (examples.size() < 3) examples.add("round " + r + ": commits=" + ok + " byKey=" + byKey + " byLabel=" + byLabel + " edges=" + edges);
                    }
                    var m = g.openManagement();
                    for (var k : m.getRelationTypes(org.janusgraph.core.PropertyKey.class)) {
                        if (!m.containsRelationType(k.name())) duplicate++;
                    }
                    m.rollback();
                }
                pool.shutdown();
                var m = g.openManagement();
                Map<String, Integer> names = new HashMap<>();
                for (var k : m.getRelationTypes(org.janusgraph.core.RelationType.class)) names.merge(k.name(), 1, Integer::sum);
                for (var k : m.getVertexLabels()) names.merge(k.name(), 1, Integer::sum);
                long dup = names.values().stream().filter(n -> n > 1).count();
                m.rollback();
                System.out.println("RESULT " + backend + " autoSchema: rounds=" + ROUNDS + " commits=" + commits + " wrong rounds=" + lost
                        + " duplicate types=" + dup + " refused=" + reasons + " " + examples);
            } catch (Throwable e) {
                System.out.println("RESULT " + backend + " autoSchema: FAILED " + e);
                e.printStackTrace();
            }
        }
        System.exit(0);
    }
}
