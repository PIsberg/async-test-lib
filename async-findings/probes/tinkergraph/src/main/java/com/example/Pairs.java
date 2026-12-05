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
 * Two transactions that start together on a graph of two vertices and one edge a-knows->b. Afterwards the graph is
 * checked: every edge has both vertices, and both of them list it. A pair that conflicts must end with one of the two
 * transactions refused.
 */
public final class Pairs {
    record Op(String name, java.util.function.BiConsumer<TinkerTransactionGraph, int[]> body) {
    }

    // ids: [0] vertex a, [1] vertex b, [2] the existing edge, [3] and [4] ids for new edges
    static final Op ADD1 = new Op("add edge a->b", (g, i) -> g.vertices(i[0]).next().addEdge("knows", g.vertices(i[1]).next(), T.id, i[3]));
    static final Op ADD2 = new Op("add another edge a->b", (g, i) -> g.vertices(i[0]).next().addEdge("knows", g.vertices(i[1]).next(), T.id, i[4]));
    static final Op DROP_EDGE = new Op("remove the edge", (g, i) -> g.edges(i[2]).next().remove());
    static final Op DROP_B = new Op("remove vertex b", (g, i) -> g.vertices(i[1]).next().remove());
    static final Op DROP_A = new Op("remove vertex a", (g, i) -> g.vertices(i[0]).next().remove());

    public static void main(String[] args) throws Exception {
        var pool = Executors.newSingleThreadExecutor();
        Op[][] pairs = {{ADD1, ADD2}, {ADD1, DROP_B}, {ADD1, DROP_A}, {ADD1, DROP_EDGE}, {DROP_EDGE, DROP_B}, {DROP_A, DROP_B}};
        for (Op[] pair : pairs) {
            var g = TinkerTransactionGraph.open();
            var barrier = new CyclicBarrier(2);
            var done = new CyclicBarrier(2);
            var next = new int[1][];
            AtomicBoolean stop = new AtomicBoolean(), secondOk = new AtomicBoolean();
            var second = pool.submit(() -> {
                while (true) {
                    barrier.await();
                    if (stop.get()) return null;
                    secondOk.set(attempt(g, pair[1], next[0]));
                    done.await();
                }
            });
            int rounds = 0, both = 0, bad = 0;
            String example = null;
            long end = System.nanoTime() + Integer.getInteger("seconds", 20) * 1_000_000_000L;
            for (int n = 0; System.nanoTime() < end; n += 10, rounds++) {
                int[] ids = {n, n + 1, n + 2, n + 3, n + 4};
                Vertex a = g.addVertex(T.id, ids[0]);
                Vertex b = g.addVertex(T.id, ids[1]);
                a.addEdge("knows", b, T.id, ids[2]);
                g.tx().commit();
                next[0] = ids;
                barrier.await(10, TimeUnit.SECONDS);
                boolean firstOk = attempt(g, pair[0], ids);
                done.await(10, TimeUnit.SECONDS);
                if (firstOk && secondOk.get()) both++;
                String wrong = check(g, ids);
                if (wrong != null) {
                    bad++;
                    if (example == null) example = "first committed=" + firstOk + " second committed=" + secondOk + ": " + wrong;
                }
                for (int k = 0; k < 2; k++) {
                    var v = g.vertices(ids[k]);
                    if (v.hasNext()) v.next().remove();
                }
                try {
                    g.tx().commit();
                } catch (Exception e) {
                    Tx.rollback(g);
                }
            }
            stop.set(true);
            barrier.await(10, TimeUnit.SECONDS);
            second.get();
            System.out.println("RESULT '" + pair[0].name() + "' with '" + pair[1].name() + "': rounds=" + rounds + " both committed=" + both + " broken graph=" + bad
                    + (example == null ? "" : "; e.g. " + example));
        }
        System.exit(0);
    }

    static boolean attempt(TinkerTransactionGraph g, Op op, int[] ids) {
        try {
            for (int spin = ThreadLocalRandom.current().nextInt(300); spin > 0; spin--) Thread.onSpinWait();
            op.body().accept(g, ids);
            g.tx().commit();
            return true;
        } catch (Exception e) {
            Tx.rollback(g);
            return false;
        }
    }

    static String check(TinkerTransactionGraph g, int[] ids) {
        List<String> wrong = new ArrayList<>();
        try {
            for (var it = g.edges(ids[2], ids[3], ids[4]); it.hasNext(); ) {
                Edge e = it.next();
                String name = e.id().equals(ids[2]) ? "old edge" : "new edge";
                Vertex out = e.outVertex(), in = e.inVertex();
                if (out == null) wrong.add(name + " has no vertex a");
                else if (!lists(out, Direction.OUT, e.id())) wrong.add("vertex a does not list the " + name);
                if (in == null) wrong.add(name + " has no vertex b");
                else if (!lists(in, Direction.IN, e.id())) wrong.add("vertex b does not list the " + name);
            }
        } finally {
            g.tx().rollback();
        }
        return wrong.isEmpty() ? null : String.join(", ", wrong);
    }

    static boolean lists(Vertex v, Direction d, Object edge) {
        for (var it = v.edges(d); it.hasNext(); ) {
            if (it.next().id().equals(edge)) return true;
        }
        return false;
    }
}
