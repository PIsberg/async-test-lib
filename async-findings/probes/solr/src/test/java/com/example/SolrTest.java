package com.example;

import java.util.*;
import java.util.concurrent.atomic.*;
import org.apache.solr.client.solrj.embedded.EmbeddedSolrServer;
import org.apache.solr.common.*;
import org.apache.solr.common.params.MapSolrParams;
import org.junit.jupiter.api.*;
import se.deversity.asynctest.AsyncTest;

/** Workers hit one embedded core: atomic inc, version-conditional read-modify-write, adds, deletes, commits. */
class SolrTest {
  static EmbeddedSolrServer s;
  static final AtomicLong incs = new AtomicLong(), optOk = new AtomicLong(), adds = new AtomicLong(), dels = new AtomicLong();
  static final AtomicInteger seq = new AtomicInteger();

  @BeforeAll static void start() throws Exception {
    s = Env.open(Env.home());
    for (String id : new String[] {"ctr", "opt"}) { var d = new SolrInputDocument(); d.addField("id", id); d.addField("n", 0L); s.add("c1", d); }
    s.commit("c1");
  }

  @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
  void mixed() throws Exception {
    int me = seq.getAndIncrement();
    var u = new SolrInputDocument(); u.addField("id", "ctr"); u.addField("n", Map.of("inc", 1L)); s.add("c1", u); incs.incrementAndGet();
    for (;;) {
      SolrDocument cur = s.getById("c1", "opt");
      var w = new SolrInputDocument(); w.addField("id", "opt"); w.addField("n", (Long) cur.getFieldValue("n") + 1); w.addField("_version_", cur.getFieldValue("_version_"));
      try { s.add("c1", w); optOk.incrementAndGet(); break; } catch (SolrException e) { if (e.code() != 409) throw e; }
    }
    var d = new SolrInputDocument(); d.addField("id", "m" + me); d.addField("n", (long) me); s.add("c1", d); adds.incrementAndGet();
    if (me % 3 == 0) { s.deleteById("c1", "m" + me); dels.incrementAndGet(); }
    if (me % 10 == 0) s.commit("c1", true, true, true);
  }

  @AfterAll static void report() throws Exception {
    s.commit("c1");
    long ctr = (Long) s.getById("c1", "ctr").getFieldValue("n"), opt = (Long) s.getById("c1", "opt").getFieldValue("n");
    long live = s.query("c1", new MapSolrParams(Map.of("q", "id:m*", "rows", "0"))).getResults().getNumFound();
    System.out.println("RESULT ctr=" + ctr + "/" + incs + " opt=" + opt + "/" + optOk + " live=" + live + " expected=" + (adds.get() - dels.get()));
    s.close();
  }
}
