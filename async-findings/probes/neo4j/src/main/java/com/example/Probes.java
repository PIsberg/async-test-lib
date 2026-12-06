package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.neo4j.graphdb.*;

/** Plain-Java scenarios against embedded Neo4j. Usage: Probes <scenario> */
public class Probes {
    static final Label U = Label.label("U"), D = Label.label("D");
    static int threads = Integer.getInteger("threads", 16), per = Integer.getInteger("per", 200);

    interface Body { void run(int t) throws Exception; }
    static void par(Body b) throws Exception {
        var ex = Executors.newFixedThreadPool(threads); var fs = new ArrayList<Future<?>>();
        var go = new CyclicBarrier(threads);
        for (int t = 0; t < threads; t++) { int tt = t; fs.add(ex.submit(() -> { go.await(); b.run(tt); return null; })); }
        for (var f : fs) f.get(); ex.shutdown();
    }

    static void unique() throws Exception {
        try (Transaction tx = Db.db.beginTx()) { tx.schema().constraintFor(U).assertPropertyIsUnique("k").create(); tx.commit(); }
        var okKeys = new ConcurrentHashMap<Long, AtomicInteger>(); var viol = new AtomicLong(); var other = new AtomicLong();
        par(t -> { for (int i = 0; i < per; i++) { long k = (i * 7 + t) % 40;
            while (true) { try (Transaction tx = Db.db.beginTx()) { tx.createNode(U).setProperty("k", k); tx.commit(); okKeys.computeIfAbsent(k, x -> new AtomicInteger()).incrementAndGet(); break; }
              catch (ConstraintViolationException e) { viol.incrementAndGet(); break; }
              catch (TransientFailureException e) { } catch (Exception e) { other.incrementAndGet(); System.out.println("other " + e); break; } } } });
        try (Transaction tx = Db.db.beginTx()) {
            Map<Object, Integer> c = new HashMap<>(); tx.findNodes(U).forEachRemaining(n -> c.merge(n.getProperty("k"), 1, Integer::sum));
            long dup = c.values().stream().filter(v -> v > 1).count();
            long bad = okKeys.entrySet().stream().filter(e -> e.getValue().get() != 1).count();
            System.out.println("unique: keys=" + c.size() + " keysWithDuplicateNodes=" + dup + " keysWithCommitCountNot1=" + bad + " violations=" + viol + " other=" + other + " nodes=" + c.values().stream().mapToInt(i -> i).sum()); }
    }

    static void schema() throws Exception {
        var ok = new AtomicInteger(); var err = new ConcurrentHashMap<String, AtomicInteger>();
        for (int round = 0; round < 20; round++) { String lbl = "S" + round; ok.set(0);
            par(t -> { try (Transaction tx = Db.db.beginTx()) { tx.schema().constraintFor(Label.label(lbl)).assertPropertyIsUnique("p").withName("c_" + lbl).create(); tx.commit(); ok.incrementAndGet(); }
              catch (Exception e) { err.computeIfAbsent(e.getClass().getSimpleName(), x -> new AtomicInteger()).incrementAndGet(); } });
            try (Transaction tx = Db.db.beginTx()) { int n = 0; for (var c : tx.schema().getConstraints(Label.label(lbl))) n++; int ix = 0; for (var i : tx.schema().getIndexes(Label.label(lbl))) ix++;
                if (n != 1 || ix != 1 || ok.get() != 1) System.out.println("schema round " + round + " constraints=" + n + " indexes=" + ix + " committed=" + ok); } }
        System.out.println("schema errors " + err);
    }

    static void dense() throws Exception {
        Node hub; try (Transaction tx = Db.db.beginTx()) { hub = tx.createNode(D); tx.commit(); } long hid; try (Transaction tx = Db.db.beginTx()) { hid = tx.findNodes(D).next().getId(); }
        var created = new AtomicLong(); var deleted = new AtomicLong();
        par(t -> { var type = RelationshipType.withName("T" + (t % 3)); var mine = new ArrayDeque<Long>();
            for (int i = 0; i < per * 5; i++) {
              while (true) { try (Transaction tx = Db.db.beginTx()) { var h = tx.getNodeById(hid);
                if (i % 4 == 3 && !mine.isEmpty()) { tx.getRelationshipById(mine.poll()).delete(); tx.commit(); deleted.incrementAndGet(); }
                else { var o = tx.createNode(); var r = h.createRelationshipTo(o, type); long id = r.getId(); tx.commit(); mine.add(id); created.incrementAndGet(); } break; }
                catch (TransientFailureException e) { } } } });
        try (Transaction tx = Db.db.beginTx()) { var h = tx.getNodeById(hid); long deg = h.getDegree(), cnt = 0; for (var r : h.getRelationships()) cnt++;
            long d0 = h.getDegree(RelationshipType.withName("T0")), c0 = 0; for (var r : h.getRelationships(RelationshipType.withName("T0"))) c0++;
            System.out.println("dense: created-deleted=" + (created.get() - deleted.get()) + " getDegree=" + deg + " iterated=" + cnt + " T0 deg=" + d0 + " iter=" + c0); }
    }

    static void createVsDelete() throws Exception {
        var dangling = new AtomicLong(); var okBoth = new AtomicLong(); var rounds = Integer.getInteger("rounds", 2000);
        for (int r = 0; r < rounds; r++) { long id; try (Transaction tx = Db.db.beginTx()) { id = tx.createNode(D).getId(); tx.commit(); }
            var ex = Executors.newFixedThreadPool(2); var bar = new CyclicBarrier(2); long fid = id;
            var del = ex.submit(() -> { bar.await(); try (Transaction tx = Db.db.beginTx()) { tx.getNodeById(fid).delete(); tx.commit(); return true; } catch (Exception e) { return false; } });
            var rel = ex.submit(() -> { bar.await(); try (Transaction tx = Db.db.beginTx()) { var a = tx.getNodeById(fid); var b = tx.createNode(); a.createRelationshipTo(b, RelationshipType.withName("X")); tx.commit(); return true; } catch (Exception e) { return false; } });
            boolean d = del.get(), c = rel.get(); ex.shutdown();
            if (d && c) okBoth.incrementAndGet(); }
        try (Transaction tx = Db.db.beginTx()) { long bad = 0; for (var rel : tx.getAllRelationships()) { try { rel.getStartNode().getId(); rel.getEndNode().getId(); } catch (Exception e) { bad++; } } dangling.set(bad); }
        System.out.println("createVsDelete: bothCommitted=" + okBoth + " danglingRels=" + dangling);
    }

    static void deadlock() throws Exception {
        long a, b; try (Transaction tx = Db.db.beginTx()) { a = tx.createNode().getId(); b = tx.createNode().getId(); tx.commit(); }
        var dl = new AtomicLong(); var ok = new AtomicLong(); long fa = a, fb = b;
        long t0 = System.nanoTime();
        for (int r = 0; r < 300; r++) { var bar = new CyclicBarrier(2); var ex = Executors.newFixedThreadPool(2);
            Callable<Void> c1 = () -> { try (Transaction tx = Db.db.beginTx()) { tx.acquireWriteLock(tx.getNodeById(fa)); bar.await(); tx.acquireWriteLock(tx.getNodeById(fb)); tx.commit(); ok.incrementAndGet(); } catch (TransientFailureException e) { dl.incrementAndGet(); } return null; };
            Callable<Void> c2 = () -> { try (Transaction tx = Db.db.beginTx()) { tx.acquireWriteLock(tx.getNodeById(fb)); bar.await(); tx.acquireWriteLock(tx.getNodeById(fa)); tx.commit(); ok.incrementAndGet(); } catch (TransientFailureException e) { dl.incrementAndGet(); } return null; };
            var f1 = ex.submit(c1); var f2 = ex.submit(c2); f1.get(30, TimeUnit.SECONDS); f2.get(30, TimeUnit.SECONDS); ex.shutdown(); }
        System.out.println("deadlock: 300 rounds, deadlocks=" + dl + " committed=" + ok + " ms=" + (System.nanoTime() - t0) / 1_000_000);
    }

    static void terminate() throws Exception {
        long id; try (Transaction tx = Db.db.beginTx()) { id = tx.createNode().getId(); tx.commit(); }
        long fid = id; var bad = new AtomicLong();
        for (int r = 0; r < 200; r++) { var holder = new CompletableFuture<Transaction>(); var held = new CountDownLatch(1);
            var ex = Executors.newFixedThreadPool(2);
            var w = ex.submit(() -> { try (Transaction tx = Db.db.beginTx()) { holder.complete(tx); tx.acquireWriteLock(tx.getNodeById(fid)); held.countDown(); for (long i = 0; i < 5_000_000_000L; i++) { tx.getNodeById(fid).setProperty("p", i); } tx.commit(); return "committed"; } catch (TransactionTerminatedException e) { return "terminated"; } catch (Exception e) { return e.toString(); } });
            held.await(); holder.get().terminate();
            var res = w.get(30, TimeUnit.SECONDS);
            try (Transaction tx = Db.db.beginTx()) { tx.acquireWriteLock(tx.getNodeById(fid)); tx.commit(); } catch (Exception e) { bad.incrementAndGet(); System.out.println("lock leaked? " + e); }
            if (!res.equals("terminated")) { bad.incrementAndGet(); System.out.println("res " + res); }
            ex.shutdown(); }
        System.out.println("terminate: 200 rounds, problems=" + bad);
    }

    static void collide() throws Exception {
        // existing nodes without the label; threads add label U (constraint on U.k) to nodes sharing k, and set k to colliding values
        try (Transaction tx = Db.db.beginTx()) { tx.schema().constraintFor(U).assertPropertyIsUnique("k").create(); tx.commit(); }
        int N = 400; try (Transaction tx = Db.db.beginTx()) { for (int i = 0; i < N; i++) tx.createNode(D).setProperty("k", (long) (i % 40)); tx.commit(); }
        par(t -> { var rnd = new Random(t); for (int i = 0; i < per * 2; i++) { long id = rnd.nextInt(N); 
            while (true) { try (Transaction tx = Db.db.beginTx()) { var n = tx.getNodeById(id + 1 + firstId); 
                switch (rnd.nextInt(3)) { case 0 -> n.addLabel(U); case 1 -> n.setProperty("k", (long) rnd.nextInt(60)); default -> n.removeLabel(U); } tx.commit(); break; }
              catch (TransientFailureException e) { } catch (ConstraintViolationException e) { break; } catch (NotFoundException e) { break; } catch (Exception e) { System.out.println("other " + e); break; } } } });
        try (Transaction tx = Db.db.beginTx()) { Map<Object, Integer> c = new HashMap<>(); tx.findNodes(U).forEachRemaining(n -> c.merge(n.getProperty("k"), 1, Integer::sum));
            System.out.println("collide: labeled=" + c.values().stream().mapToInt(i -> i).sum() + " keysWithDuplicates=" + c.values().stream().filter(v -> v > 1).count());
            // index vs scan: lookup by key through index must agree with a label scan
            long mism = 0; for (long k = 0; k < 60; k++) { long viaIdx = tx.findNodes(U, "k", k).stream().count(); long scan = tx.findNodes(U).stream().filter(n -> n.getProperty("k", -1L).equals(0L) ).count(); }
            for (long k = 0; k < 60; k++) { long viaIdx = tx.findNodes(U, "k", k).stream().count(); final long kk = k; long scan = tx.findNodes(U).stream().filter(n -> Long.valueOf(kk).equals(n.getProperty("k", null))).count(); if (viaIdx != scan) { mism++; System.out.println("index/scan mismatch k=" + k + " idx=" + viaIdx + " scan=" + scan); } }
            System.out.println("collide: index-vs-scan mismatches=" + mism); }
    }
    static long firstId = 0;

    static void merge() throws Exception {
        try (Transaction tx = Db.db.beginTx()) { tx.schema().constraintFor(U).assertPropertyIsUnique("k").create(); tx.commit(); }
        var failed = new AtomicLong(); var ok = new AtomicLong();
        par(t -> { for (int i = 0; i < per; i++) { while (true) { try (Transaction tx = Db.db.beginTx()) { tx.execute("MERGE (n:U {k: $k}) ON CREATE SET n.c = 1 ON MATCH SET n.m = coalesce(n.m,0)+1", Map.of("k", (long) (i % 25))).close(); tx.commit(); ok.incrementAndGet(); break; }
            catch (TransientFailureException e) { } catch (Exception e) { failed.incrementAndGet(); if (failed.get() < 5) System.out.println("merge failure " + e); break; } } } });
        try (Transaction tx = Db.db.beginTx()) { long nodes = tx.findNodes(U).stream().count(); long sumM = tx.findNodes(U).stream().mapToLong(n -> ((Number) n.getProperty("m", 0L)).longValue()).sum();
            System.out.println("merge: ok=" + ok + " failed=" + failed + " nodes=" + nodes + " (expect 25) sum(m)=" + sumM + " expected=" + (ok.get() - nodes)); }
    }

    static void shutdown() throws Exception {
        // writers commit increments to distinct counters while the DBMS shuts down; after restart every acknowledged commit must be present
        var acked = new AtomicLongArray(threads); var hung = new AtomicLong(); var errs = new ConcurrentHashMap<String, AtomicInteger>();
        try (Transaction tx = Db.db.beginTx()) { for (int t = 0; t < threads; t++) { var n = tx.createNode(D); n.setProperty("t", (long) t); n.setProperty("n", 0L); } tx.commit(); }
        var stop = new AtomicBoolean(); var ex = Executors.newFixedThreadPool(threads); var fs = new ArrayList<Future<?>>();
        for (int t = 0; t < threads; t++) { int tt = t; fs.add(ex.submit(() -> { while (!stop.get()) { try (Transaction tx = Db.db.beginTx()) { var n = tx.findNode(D, "t", (long) tt); n.setProperty("n", (Long) n.getProperty("n") + 1); tx.commit(); acked.incrementAndGet(tt); } catch (Throwable e) { errs.computeIfAbsent(e.getClass().getSimpleName(), x -> new AtomicInteger()).incrementAndGet(); if (stop.get()) return null; } } return null; })); }
        Thread.sleep(Integer.getInteger("warm", 2000));
        long t0 = System.nanoTime(); var sd = CompletableFuture.runAsync(() -> Db.dbms.shutdown()); try { sd.get(60, TimeUnit.SECONDS); } catch (TimeoutException e) { hung.incrementAndGet(); System.out.println("SHUTDOWN HUNG"); }
        stop.set(true); for (var fu : fs) { try { fu.get(30, TimeUnit.SECONDS); } catch (TimeoutException e) { hung.incrementAndGet(); System.out.println("WRITER HUNG"); } }
        ex.shutdownNow();
        System.out.println("shutdown: ms=" + (System.nanoTime() - t0) / 1_000_000 + " hung=" + hung + " errors=" + errs);
        Db.dbms = new org.neo4j.dbms.api.DatabaseManagementServiceBuilder(Db.home).build(); Db.db = Db.dbms.database("neo4j");
        long lost = 0, ahead = 0; try (Transaction tx = Db.db.beginTx()) { for (int t = 0; t < threads; t++) { long n = (Long) tx.findNode(D, "t", (long) t).getProperty("n"); if (n < acked.get(t)) { lost += acked.get(t) - n; System.out.println("t" + t + " persisted=" + n + " acked=" + acked.get(t)); } else ahead += n - acked.get(t); } }
        System.out.println("shutdown: acknowledged-but-missing=" + lost + " committed-but-unacked=" + ahead);
    }

    static void indexPop() throws Exception {
        int N = 20000; try (Transaction tx = Db.db.beginTx()) { for (int i = 0; i < N; i++) tx.createNode(D).setProperty("v", (long) (i % 500)); tx.commit(); }
        var stop = new AtomicBoolean(); var ex = Executors.newFixedThreadPool(4); var fs = new ArrayList<Future<?>>();
        for (int t = 0; t < 4; t++) { int tt = t; fs.add(ex.submit(() -> { var rnd = new Random(tt); while (!stop.get()) { try (Transaction tx = Db.db.beginTx()) { for (int j = 0; j < 20; j++) { var n = tx.createNode(D); n.setProperty("v", (long) rnd.nextInt(500)); } 
            tx.findNodes(D, "v", (long) rnd.nextInt(500)).stream().limit(5).forEach(n -> { try { n.setProperty("v", (long) rnd.nextInt(500)); } catch (Exception e) { } }); tx.commit(); } catch (Exception e) { } } return null; })); }
        Thread.sleep(300);
        try (Transaction tx = Db.db.beginTx()) { tx.schema().indexFor(D).on("v").withName("dv").create(); tx.commit(); }
        try (Transaction tx = Db.db.beginTx()) { tx.schema().awaitIndexesOnline(120, TimeUnit.SECONDS); }
        Thread.sleep(1000); stop.set(true); for (var fu : fs) fu.get(); ex.shutdown();
        long mism = 0; try (Transaction tx = Db.db.beginTx()) { for (long v = 0; v < 500; v++) { long idx = tx.findNodes(D, "v", v).stream().count(); final long vv = v; long scan = tx.execute("MATCH (n:D) USING SCAN n:D WHERE n.v = $v RETURN count(n) AS c", Map.of("v", v)).stream().mapToLong(r -> (Long) r.get("c")).sum(); if (idx != scan) { mism++; if (mism < 5) System.out.println("v=" + v + " idx=" + idx + " scan=" + scan); } } }
        System.out.println("indexPop: mismatches between index seek and label scan=" + mism);
    }

    static void cypherInc() throws Exception {
        try (Transaction tx = Db.db.beginTx()) { tx.createNode(D).setProperty("n", 0L); tx.commit(); }
        var ok = new AtomicLong();
        par(t -> { for (int i = 0; i < per; i++) while (true) { try (Transaction tx = Db.db.beginTx()) { tx.execute("MATCH (n:D) SET n.n = n.n + 1").close(); tx.commit(); ok.incrementAndGet(); break; } catch (TransientFailureException e) { } } });
        try (Transaction tx = Db.db.beginTx()) { System.out.println("cypherInc: committed=" + ok + " value=" + tx.findNodes(D).next().getProperty("n")); }
    }

    public static void main(String[] a) throws Exception {
        Db.start();
        try { for (var s : a) switch (s) { case "unique" -> unique(); case "schema" -> schema(); case "dense" -> dense(); case "cvd" -> createVsDelete(); case "deadlock" -> deadlock(); case "terminate" -> terminate(); case "collide" -> { try (Transaction tx = Db.db.beginTx()) { firstId = tx.createNode().getId(); tx.rollback(); } collide(); } case "merge" -> merge(); case "indexpop" -> indexPop(); case "cinc" -> cypherInc(); case "shutdown" -> shutdown(); default -> throw new IllegalArgumentException(s); } }
        finally { Db.stop(); }
    }
}
