package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.tinkerpop.gremlin.structure.Direction;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerTransactionGraph;

/**
 * Transactions that do touch the same elements; no index. counter: increments of one property. bank: transfers between
 * accounts. edges: concurrent adding and removing of edges and vertices. readd: one thread removes a vertex while
 * another adds a vertex with the same id.
 */
public final class Conflicts {
    static final int THREADS = Integer.getInteger("threads", 8);

    public static void main(String[] args) throws Exception {
        var pool = Executors.newFixedThreadPool(THREADS);
        List<String> only = args.length > 0 ? List.of(args) : List.of("counter", "bank", "edges", "readd");
        if (only.contains("counter")) counter(pool);
        if (only.contains("bank")) bank(pool);
        if (only.contains("edges")) edges(pool);
        if (only.contains("readd")) readd(pool);
        System.exit(0);
    }

    interface Body {
        void run(int thread, Random r) throws Exception;
    }

    static Map<String, Integer> together(ExecutorService pool, int threads, long millis, Body body) throws Exception {
        Map<String, Integer> thrown = new ConcurrentHashMap<>();
        long end = System.nanoTime() + millis * 1_000_000;
        List<Future<?>> fs = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            int me = t;
            fs.add(pool.submit(() -> {
                var r = new Random(me);
                while (System.nanoTime() < end) {
                    try {
                        body.run(me, r);
                    } catch (Exception e) {
                        String what = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).replaceAll("[0-9]+", "N");
                        thrown.merge(what, 1, Integer::sum);
                    }
                }
                return null;
            }));
        }
        for (var f : fs) f.get(millis + 60_000, TimeUnit.MILLISECONDS);
        return thrown;
    }

    static void counter(ExecutorService pool) throws Exception {
        var g = TinkerTransactionGraph.open();
        g.addVertex(T.id, 1, "n", 0);
        g.tx().commit();
        LongAdder ok = new LongAdder(), conflicts = new LongAdder();
        var thrown = together(pool, THREADS, 15_000, (me, r) -> {
            if (Tx.commit(g, () -> {
                Vertex v = g.vertices(1).next();
                v.property("n", (int) v.value("n") + 1);
            })) ok.increment();
            else conflicts.increment();
        });
        System.out.println("RESULT counter: committed increments=" + ok + " value=" + g.vertices(1).next().<Integer>value("n") + " conflicts=" + conflicts + " thrown=" + thrown);
        g.tx().rollback();
    }

    static void bank(ExecutorService pool) throws Exception {
        var g = TinkerTransactionGraph.open();
        int accounts = 10;
        for (int i = 0; i < accounts; i++) g.addVertex(T.id, i, "balance", 1000);
        g.tx().commit();
        LongAdder ok = new LongAdder(), conflicts = new LongAdder();
        var thrown = together(pool, THREADS, 15_000, (me, r) -> {
            int a = r.nextInt(accounts), b = (a + 1 + r.nextInt(accounts - 1)) % accounts;
            if (Tx.commit(g, () -> {
                Vertex from = g.vertices(a).next(), to = g.vertices(b).next();
                from.property("balance", (int) from.value("balance") - 1);
                to.property("balance", (int) to.value("balance") + 1);
            })) ok.increment();
            else conflicts.increment();
        });
        int sum = 0;
        for (var it = g.vertices(); it.hasNext(); ) sum += it.next().<Integer>value("balance");
        g.tx().rollback();
        System.out.println("RESULT bank: committed transfers=" + ok + " total=" + sum + " of " + accounts * 1000 + " conflicts=" + conflicts + " thrown=" + thrown);
    }

    static void edges(ExecutorService pool) throws Exception {
        var g = TinkerTransactionGraph.open();
        int vertices = 30;
        for (int i = 0; i < vertices; i++) g.addVertex(T.id, i);
        g.tx().commit();
        Set<Object> live = ConcurrentHashMap.newKeySet();
        LongAdder ok = new LongAdder(), conflicts = new LongAdder();
        AtomicInteger ids = new AtomicInteger(1000);
        var thrown = together(pool, THREADS, 20_000, (me, r) -> {
            int what = r.nextInt(100);
            if (what < 55) {
                int id = ids.incrementAndGet(), a = r.nextInt(vertices), b = r.nextInt(vertices);
                if (Tx.commit(g, () -> {
                    var from = g.vertices(a);
                    var to = g.vertices(b);
                    if (from.hasNext() && to.hasNext()) from.next().addEdge("knows", to.next(), T.id, id);
                })) ok.increment();
                else conflicts.increment();
            } else if (what < 90) {
                if (Tx.commit(g, () -> {
                    var out = g.vertices(r.nextInt(vertices));
                    if (!out.hasNext()) return;
                    var es = out.next().edges(Direction.OUT);
                    if (es.hasNext()) es.next().remove();
                })) ok.increment();
                else conflicts.increment();
            } else {
                int a = r.nextInt(vertices);
                if (Tx.commit(g, () -> {
                    var v = g.vertices(a);
                    if (v.hasNext()) v.next().remove();
                    else g.addVertex(T.id, a);
                })) ok.increment();
                else conflicts.increment();
            }
        });
        Set<Object> present = new HashSet<>();
        g.vertices().forEachRemaining(v -> present.add(v.id()));
        Map<Object, Edge> all = new HashMap<>();
        g.edges().forEachRemaining(e -> all.put(e.id(), e));
        int dangling = 0, unlisted = 0, ghosts = 0;
        for (Edge e : all.values()) {
            Object out = e.outVertex() == null ? null : e.outVertex().id(), in = e.inVertex() == null ? null : e.inVertex().id();
            if (!present.contains(out) || !present.contains(in)) dangling++;
        }
        for (Object id : present) {
            Vertex v = g.vertices(id).next();
            Set<Object> listed = new HashSet<>();
            for (var it = v.edges(Direction.OUT); it.hasNext(); ) {
                Edge e = it.next();
                if (e == null) ghosts++;
                else listed.add(e.id());
            }
            for (Edge e : all.values()) if (e.outVertex() != null && id.equals(e.outVertex().id()) && !listed.contains(e.id())) unlisted++;
        }
        g.tx().rollback();
        System.out.println("RESULT edges: commits=" + ok + " conflicts=" + conflicts + " vertices=" + present.size() + " edges=" + all.size() + " edges with a missing end=" + dangling
                + " edges their vertex does not list=" + unlisted + " null edges listed=" + ghosts + " thrown=" + thrown);
    }

    static void readd(ExecutorService pool) throws Exception {
        var g = TinkerTransactionGraph.open();
        int rounds = 200_000, lost = 0, bothFailed = 0, added = 0;
        Map<String, Integer> thrown = new ConcurrentHashMap<>();
        var barrier = new CyclicBarrier(2);
        var done = new CyclicBarrier(2);
        AtomicBoolean addOk = new AtomicBoolean();
        long end = System.nanoTime() + 30_000_000_000L;
        AtomicBoolean stop = new AtomicBoolean();
        var adder = pool.submit(() -> {
            for (int i = 0; ; i++) {
                barrier.await();
                if (stop.get()) return null;
                int id = i;
                boolean ok = false;
                var r = ThreadLocalRandom.current();
                for (int spin = r.nextInt(400); spin > 0; spin--) Thread.onSpinWait();
                try {
                    ok = Tx.commit(g, () -> g.addVertex(T.id, id, "who", "second"));
                } catch (IllegalArgumentException alreadyThere) {
                    // the removal had not committed yet
                } catch (Exception e) {
                    thrown.merge("second: " + e.getClass().getSimpleName() + " " + String.valueOf(e.getMessage()).replaceAll("[0-9]+", "N"), 1, Integer::sum);
                    Tx.rollback(g);
                }
                addOk.set(ok);
                done.await();
            }
        });
        int i = 0;
        for (; i < rounds && System.nanoTime() < end; i++) {
            g.addVertex(T.id, i, "who", "first");
            g.tx().commit();
            barrier.await(10, TimeUnit.SECONDS);
            int id = i;
            try {
                Tx.commit(g, () -> g.vertices(id).next().remove());
            } catch (Exception e) {
                thrown.merge("first: " + e.getClass().getSimpleName() + " " + String.valueOf(e.getMessage()).replaceAll("[0-9]+", "N"), 1, Integer::sum);
                Tx.rollback(g);
            }
            done.await(10, TimeUnit.SECONDS);
            if (addOk.get()) {
                added++;
                if (!g.vertices(id).hasNext()) lost++;
                g.tx().rollback();
            }
        }
        stop.set(true);
        barrier.await(10, TimeUnit.SECONDS);
        adder.get();
        System.out.println("RESULT readd: rounds=" + i + " second add committed=" + added + " of those, vertex absent afterwards=" + lost + " thrown=" + thrown);
    }
}
