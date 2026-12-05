package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerTransactionGraph;

/**
 * An indexed property under concurrent transactions that never touch the same vertex. Every thread owns its vertices and
 * moves them between a few colours. When all threads have finished, a lookup by colour through the index must find the
 * same vertices as reading every vertex. -Dindex=false runs the same load without an index.
 */
public final class Index {
    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 8), owned = Integer.getInteger("owned", 5), colours = Integer.getInteger("colours", 4);
        int rounds = Integer.getInteger("rounds", 20), updates = Integer.getInteger("updates", 500);
        boolean index = Boolean.parseBoolean(System.getProperty("index", "true"));
        var pool = Executors.newFixedThreadPool(threads);
        int badRounds = 0;
        Map<String, Integer> totalThrown = new TreeMap<>();
        long totalStale = 0, totalDiffers = 0;
        long totalMissing = 0, totalExtra = 0, conflicts = 0, commits = 0;
        for (int round = 0; round < rounds; round++) {
            var g = TinkerTransactionGraph.open();
            if (index) g.createIndex("colour", Vertex.class);
            for (int id = 0; id < threads * owned; id++) g.addVertex(org.apache.tinkerpop.gremlin.structure.T.id, id, "colour", "c0");
            g.tx().commit();
            LongAdder bad = new LongAdder(), ok = new LongAdder();
            Map<String, Integer> thrown = new ConcurrentHashMap<>();
            Map<Integer, String> lastCommitted = new ConcurrentHashMap<>();
            LongAdder stale = new LongAdder();
            List<Future<?>> fs = new ArrayList<>();
            var go = new CountDownLatch(1);
            for (int t = 0; t < threads; t++) {
                int me = t;
                fs.add(pool.submit(() -> {
                    var r = new Random(me);
                    go.await();
                    for (int i = 0; i < updates; i++) {
                        int id = me * owned + r.nextInt(owned);
                        String colour = "c" + r.nextInt(colours);
                        try {
                            // only this thread writes the vertex, so it must read what it last committed
                            if (!lastCommitted.getOrDefault(id, "c0").equals(g.vertices(id).next().value("colour"))) stale.increment();
                            if (Tx.commit(g, () -> g.vertices(id).next().property("colour", colour))) {
                                ok.increment();
                                lastCommitted.put(id, colour);
                            } else {
                                bad.increment();
                            }
                        } catch (Exception e) {
                            // not the documented TransactionException; Tx.commit has called rollback()
                            thrown.merge(e.getClass().getSimpleName(), 1, Integer::sum);
                        }
                    }
                    return null;
                }));
            }
            go.countDown();
            for (var f : fs) f.get(120, TimeUnit.SECONDS);
            Map<String, Set<Object>> scan = new HashMap<>();
            g.vertices().forEachRemaining(v -> scan.computeIfAbsent(v.value("colour"), x -> new TreeSet<>()).add(v.id()));
            g.tx().rollback();
            int missing = 0, extra = 0;
            for (int c = 0; c < colours; c++) {
                Set<Object> found = new TreeSet<>();
                g.traversal().V().has("colour", "c" + c).forEachRemaining(v -> found.add(v.id()));
                g.tx().rollback();
                Set<Object> want = scan.getOrDefault("c" + c, Set.of());
                for (var x : want) if (!found.contains(x)) missing++;
                for (var x : found) if (!want.contains(x)) extra++;
            }
            int differs = 0;
            for (int id = 0; id < threads * owned; id++) {
                if (!lastCommitted.getOrDefault(id, "c0").equals(g.vertices(id).next().value("colour"))) differs++;
                g.tx().rollback();
            }
            for (var e : thrown.entrySet()) totalThrown.merge(e.getKey(), e.getValue(), Integer::sum);
            totalStale += stale.sum();
            totalDiffers += differs;
            if (missing + extra > 0) {
                badRounds++;
                if (badRounds <= 3) System.out.println("RESULT round " + round + ": of " + threads * owned + " vertices the lookup by colour misses " + missing + " and wrongly returns " + extra
                        + "; commit threw " + thrown + "; writer read other than its last commit " + stale + " times; committed value differs for " + differs);
            }
            totalMissing += missing;
            totalExtra += extra;
            conflicts += bad.sum();
            commits += ok.sum();
        }
        System.out.println("RESULT   commits that threw something else than TransactionException " + totalThrown + "; a writer read other than its last commit " + totalStale
                + " times; vertices whose committed value differs from the last commit that returned " + totalDiffers);
        System.out.println("RESULT index=" + index + " threads=" + threads + " vertices=" + threads * owned + " colours=" + colours + ": rounds with a wrong lookup " + badRounds + " of " + rounds
                + ", missing=" + totalMissing + " extra=" + totalExtra + " (commits=" + commits + " conflicts=" + conflicts + ")");
        System.exit(0);
    }
}
