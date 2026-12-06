package com.example;

import java.util.*;
import org.apache.solr.client.solrj.embedded.EmbeddedSolrServer;
import org.apache.solr.common.*;
import org.apache.solr.common.params.MapSolrParams;

/**
 * Interrupts a thread blocked in commit(waitSearcher=true) while the new searcher warms.
 * Contract under test: either commit throws / the interrupt flag survives, or the new docs are searchable on return.
 */
public final class InterruptCommit {
  static long visible(EmbeddedSolrServer s) throws Exception {
    return s.query("c1", new MapSolrParams(Map.of("q", "*:*", "rows", "0"))).getResults().getNumFound();
  }
  public static void main(String[] a) throws Exception {
    System.setProperty("warm.ms", "1500");
    try (var s = Env.open(Env.home())) {
      s.commit("c1"); // first searcher
      int rounds = Integer.getInteger("rounds", 5), bad = 0;
      for (int r = 1; r <= rounds; r++) {
        var d = new SolrInputDocument(); d.addField("id", "i" + r); s.add("c1", d);
        final Thread[] t = new Thread[1]; final Object[] res = new Object[4];
        t[0] = new Thread(() -> {
          long t0 = System.nanoTime();
          try { s.commit("c1", true, true); res[0] = "returned after " + (System.nanoTime() - t0) / 1_000_000 + " ms"; }
          catch (Exception e) { res[0] = "threw " + e; }
          res[1] = Thread.currentThread().isInterrupted();
          res[3] = (System.nanoTime() - t0) / 1_000_000;
          try { res[2] = visible(s); } catch (Exception e) { res[2] = "q-err " + e; }
        });
        t[0].start(); Thread.sleep(400); t[0].interrupt(); t[0].join(30000);
        boolean silent = String.valueOf(res[0]).startsWith("returned") && Boolean.FALSE.equals(res[1]);
        boolean stale = res[2] instanceof Long l && l < r;
        System.out.println("round " + r + ": commit " + res[0] + ", flag kept=" + res[1] + ", docs visible right after=" + res[2] + " of " + r + (silent ? "  INTERRUPT LOST" : "") + (stale ? "  STALE" : ""));
        if (silent) bad++;
      }
      System.out.println("INTERRUPT_LOST=" + bad + "/" + rounds);
    }
  }
}
