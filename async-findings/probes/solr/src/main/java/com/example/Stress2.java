package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.solr.client.solrj.*;
import org.apache.solr.client.solrj.embedded.EmbeddedSolrServer;
import org.apache.solr.client.solrj.request.CoreAdminRequest;
import org.apache.solr.common.*;
import org.apache.solr.common.params.*;

/** Reload, close, delete-by-query and real-time-get scenarios. */
public final class Stress2 {
  static final String C = "c1";

  /** Acknowledged adds must survive core reloads running concurrently. */
  public static long reloadWhileAdding(EmbeddedSolrServer s, int threads, int per) throws Exception {
    AtomicBoolean stop = new AtomicBoolean(); AtomicLong acked = new AtomicLong(); AtomicLong errs = new AtomicLong();
    Thread rl = new Thread(() -> {
      while (!stop.get()) {
        try { CoreAdminRequest.reloadCore(C, s); } catch (Exception e) { errs.incrementAndGet(); System.out.println("reload err " + e); }
      }
    });
    rl.start();
    ExecutorService ex = Executors.newFixedThreadPool(threads); List<Future<?>> fs = new ArrayList<>();
    for (int i = 0; i < threads; i++) { final int me = i; fs.add(ex.submit(() -> {
      for (int k = 0; k < per; k++) {
        var u = new SolrInputDocument(); u.addField("id", "r" + me + "-" + k); u.addField("n", (long) k);
        try { s.add(C, u); acked.incrementAndGet(); } catch (Exception e) { errs.incrementAndGet(); System.out.println("add err " + e); }
      }
    })); }
    for (var f : fs) f.get(180, TimeUnit.SECONDS);
    stop.set(true); rl.join(60000); ex.shutdownNow();
    s.commit(C);
    long got = s.query(C, new MapSolrParams(Map.of("q", "id:r*", "rows", "0"))).getResults().getNumFound();
    System.out.println("reloadWhileAdding acked=" + acked + " got=" + got + " errs=" + errs);
    return Math.abs(acked.get() - got);
  }

  /** Atomic increment racing with reload. */
  public static long incWithReload(EmbeddedSolrServer s, int threads, int per) throws Exception {
    var d = new SolrInputDocument(); d.addField("id", "rc"); d.addField("n", 0L); s.add(C, d); s.commit(C);
    AtomicBoolean stop = new AtomicBoolean(); AtomicLong acked = new AtomicLong();
    Thread rl = new Thread(() -> { while (!stop.get()) { try { CoreAdminRequest.reloadCore(C, s); } catch (Exception e) {} } });
    rl.start();
    ExecutorService ex = Executors.newFixedThreadPool(threads); List<Future<?>> fs = new ArrayList<>();
    for (int i = 0; i < threads; i++) fs.add(ex.submit(() -> {
      for (int k = 0; k < per; k++) {
        var u = new SolrInputDocument(); u.addField("id", "rc"); u.addField("n", Map.of("inc", 1L));
        try { s.add(C, u); acked.incrementAndGet(); } catch (Exception e) { System.out.println("inc err " + e); }
      }
    }));
    for (var f : fs) f.get(180, TimeUnit.SECONDS);
    stop.set(true); rl.join(60000); ex.shutdownNow();
    s.commit(C);
    long got = (Long) s.getById(C, "rc").getFieldValue("n");
    System.out.println("incWithReload acked=" + acked + " got=" + got);
    return Math.abs(acked.get() - got);
  }

  /** Real-time get of a counter doc must never go backwards while one writer increments it. */
  public static long rtgMonotonic(EmbeddedSolrServer s, int readers, int writes) throws Exception {
    var d = new SolrInputDocument(); d.addField("id", "mono"); d.addField("n", 0L); s.add(C, d);
    AtomicBoolean stop = new AtomicBoolean(); AtomicLong back = new AtomicLong(); AtomicLong missing = new AtomicLong();
    ExecutorService ex = Executors.newFixedThreadPool(readers + 2); List<Future<?>> fs = new ArrayList<>();
    for (int i = 0; i < readers; i++) fs.add(ex.submit(() -> {
      long last = -1;
      while (!stop.get()) {
        try {
          SolrDocument cur = s.getById(C, "mono");
          if (cur == null) { missing.incrementAndGet(); continue; }
          long n = (Long) cur.getFieldValue("n");
          if (n < last) back.incrementAndGet(); last = Math.max(last, n);
        } catch (Exception e) { }
      }
    }));
    Future<?> committer = ex.submit(() -> { while (!stop.get()) { try { s.commit(C, true, true, Math.random() < 0.5); } catch (Exception e) {} } });
    for (int k = 1; k <= writes; k++) { var u = new SolrInputDocument(); u.addField("id", "mono"); u.addField("n", (long) k); s.add(C, u); }
    stop.set(true); for (var f : fs) f.get(60, TimeUnit.SECONDS); committer.get(60, TimeUnit.SECONDS); ex.shutdownNow();
    System.out.println("rtgMonotonic backwards=" + back + " missing=" + missing);
    return back.get() + missing.get();
  }

  /** deleteByQuery racing adds that match: afterwards no doc added BEFORE the delete returned may match, ... counted loosely. */
  public static long dbqRace(EmbeddedSolrServer s, int threads, int per) throws Exception {
    AtomicLong deletedAfterAck = new AtomicLong();
    ExecutorService ex = Executors.newFixedThreadPool(threads); List<Future<?>> fs = new ArrayList<>();
    for (int i = 0; i < threads; i++) { final int me = i; fs.add(ex.submit(() -> {
      for (int k = 0; k < per; k++) {
        String id = "q" + me + "-" + k;
        var u = new SolrInputDocument(); u.addField("id", id); u.addField("n", 7L); u.addField("t", "grp" + me);
        try {
          s.add(C, u);
          s.deleteByQuery(C, "t:grp" + me + " AND n:7");   // own group: everything acked before must be gone
          s.commit(C, true, true);
          long left = s.query(C, new MapSolrParams(Map.of("q", "id:" + id, "rows", "0"))).getResults().getNumFound();
          if (left != 0) deletedAfterAck.incrementAndGet();
        } catch (Exception e) { System.out.println("dbq err " + e); }
      }
    })); }
    for (var f : fs) f.get(240, TimeUnit.SECONDS); ex.shutdownNow();
    System.out.println("dbqRace survivors=" + deletedAfterAck);
    return deletedAfterAck.get();
  }

  /** close() during writes: must return, writers must see an error rather than hang. */
  public static long closeDuringWrites(int threads) throws Exception {
    var home = Env.home(); var s = Env.open(home);
    AtomicLong hung = new AtomicLong(); AtomicBoolean go = new AtomicBoolean(true);
    ExecutorService ex = Executors.newFixedThreadPool(threads); List<Future<?>> fs = new ArrayList<>();
    for (int i = 0; i < threads; i++) { final int me = i; fs.add(ex.submit(() -> {
      for (int k = 0; go.get(); k++) { var u = new SolrInputDocument(); u.addField("id", me + "-" + k); try { s.add(C, u); if (k % 20 == 0) s.commit(C); } catch (Exception e) { return; } }
    })); }
    Thread.sleep(1500);
    long t0 = System.nanoTime(); s.close(); go.set(false);
    System.out.println("close took ms=" + (System.nanoTime() - t0) / 1_000_000);
    for (var f : fs) { try { f.get(30, TimeUnit.SECONDS); } catch (TimeoutException e) { hung.incrementAndGet(); } }
    ex.shutdownNow();
    System.out.println("closeDuringWrites hungWriters=" + hung);
    return hung.get();
  }

  public static void main(String[] a) throws Exception {
    int th = Integer.getInteger("threads", 8), per = Integer.getInteger("per", 200);
    var home = Env.home(); long v = 0;
    try (var s = Env.open(home)) {
      v += reloadWhileAdding(s, th, per);
      v += incWithReload(s, th, per / 2);
      v += rtgMonotonic(s, 4, 5000);
      v += dbqRace(s, th, per / 4);
    }
    v += closeDuringWrites(th);
    System.out.println("VIOLATIONS=" + v);
  }
}
