package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.solr.client.solrj.*;
import org.apache.solr.client.solrj.embedded.EmbeddedSolrServer;
import org.apache.solr.common.*;
import org.apache.solr.common.params.*;

/** Agent-free scenarios. Each returns a violation count (0 = clean). */
public final class Stress {
  static final String C = "c1";

  static long count(EmbeddedSolrServer s) throws Exception {
    return s.query(C, new MapSolrParams(Map.of("q", "*:*", "rows", "0"))).getResults().getNumFound();
  }

  static void run(int threads, Callable<Void>[] tasks) throws Exception {
    ExecutorService ex = Executors.newFixedThreadPool(threads);
    CyclicBarrier b = new CyclicBarrier(tasks.length);
    List<Future<Void>> fs = new ArrayList<>();
    for (Callable<Void> t : tasks) fs.add(ex.submit(() -> { b.await(); return t.call(); }));
    for (Future<Void> f : fs) f.get(120, TimeUnit.SECONDS);
    ex.shutdownNow();
  }

  /** Atomic increment: N threads x M inc on one doc; final n must equal N*M. */
  public static long atomicInc(EmbeddedSolrServer s, int threads, int per) throws Exception {
    var d = new SolrInputDocument(); d.addField("id", "ctr"); d.addField("n", 0L); s.add(C, d); s.commit(C);
    @SuppressWarnings("unchecked") Callable<Void>[] ts = new Callable[threads];
    for (int i = 0; i < threads; i++) ts[i] = () -> {
      for (int k = 0; k < per; k++) {
        var u = new SolrInputDocument(); u.addField("id", "ctr"); u.addField("n", Map.of("inc", 1L));
        s.add(C, u);
      }
      return null;
    };
    run(threads, ts);
    s.commit(C);
    long got = (Long) s.getById(C, "ctr").getFieldValue("n");
    long want = (long) threads * per;
    System.out.println("atomicInc want=" + want + " got=" + got);
    return want - got;
  }

  /** Optimistic read-modify-write with _version_ and 409 retry: successes must equal final value. */
  public static long optimistic(EmbeddedSolrServer s, int threads, int per) throws Exception {
    var d = new SolrInputDocument(); d.addField("id", "opt"); d.addField("n", 0L); s.add(C, d); s.commit(C);
    AtomicLong ok = new AtomicLong();
    @SuppressWarnings("unchecked") Callable<Void>[] ts = new Callable[threads];
    for (int i = 0; i < threads; i++) ts[i] = () -> {
      for (int k = 0; k < per; ) {
        SolrDocument cur = s.getById(C, "opt");
        long v = (Long) cur.getFieldValue("_version_");
        long n = (Long) cur.getFieldValue("n");
        var u = new SolrInputDocument(); u.addField("id", "opt"); u.addField("n", n + 1); u.addField("_version_", v);
        try { s.add(C, u); ok.incrementAndGet(); k++; }
        catch (SolrException e) { if (e.code() != 409) throw e; }
      }
      return null;
    };
    run(threads, ts);
    s.commit(C);
    long got = (Long) s.getById(C, "opt").getFieldValue("n");
    System.out.println("optimistic successes=" + ok.get() + " final=" + got);
    return Math.abs(ok.get() - got) + Math.abs((long) threads * per - got);
  }

  /** Create-if-absent (_version_=-1): exactly one of N creators must win per id. */
  public static long createOnce(EmbeddedSolrServer s, int threads, int ids) throws Exception {
    AtomicLong wins = new AtomicLong();
    @SuppressWarnings("unchecked") Callable<Void>[] ts = new Callable[threads];
    for (int i = 0; i < threads; i++) { final int me = i; ts[i] = () -> {
      for (int k = 0; k < ids; k++) {
        var u = new SolrInputDocument(); u.addField("id", "co" + k); u.addField("n", (long) me); u.addField("_version_", -1L);
        try { s.add(C, u); wins.incrementAndGet(); } catch (SolrException e) { if (e.code() != 409) throw e; }
      }
      return null; }; }
    run(threads, ts);
    System.out.println("createOnce wins=" + wins.get() + " ids=" + ids);
    return Math.abs(wins.get() - ids);
  }

  /** Disjoint adds with interleaved commits and deletes: final count must match. */
  public static long addDeleteCommit(EmbeddedSolrServer s, int threads, int per) throws Exception {
    @SuppressWarnings("unchecked") Callable<Void>[] ts = new Callable[threads];
    for (int i = 0; i < threads; i++) { final int me = i; ts[i] = () -> {
      for (int k = 0; k < per; k++) {
        var u = new SolrInputDocument(); u.addField("id", "a" + me + "-" + k); u.addField("n", (long) k); s.add(C, u);
        if (k % 7 == 0) s.commit(C, true, true, true);
        if (k % 3 == 0) s.deleteById(C, "a" + me + "-" + k);
      }
      return null; }; }
    run(threads, ts);
    s.commit(C);
    long want = 0; for (int k = 0; k < per; k++) if (k % 3 != 0) want++; want *= threads;
    long got = s.query(C, new MapSolrParams(Map.of("q", "id:a*", "rows", "0"))).getResults().getNumFound();
    System.out.println("addDeleteCommit want=" + want + " got=" + got);
    return Math.abs(want - got);
  }

  public static void main(String[] a) throws Exception {
    int th = Integer.getInteger("threads", 8), per = Integer.getInteger("per", 100);
    var home = Env.home();
    try (var s = Env.open(home)) {
      long v = 0;
      v += atomicInc(s, th, per);
      v += optimistic(s, th, per);
      v += createOnce(s, th, per);
      v += addDeleteCommit(s, th, per);
      System.out.println("VIOLATIONS=" + v);
    }
  }
}
