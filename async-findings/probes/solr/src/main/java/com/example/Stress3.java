package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.solr.client.solrj.embedded.EmbeddedSolrServer;
import org.apache.solr.common.*;

/** Two writers set different fields of the same docs by atomic update; neither field may be lost. */
public final class Stress3 {
  public static void main(String[] a) throws Exception {
    int docs = Integer.getInteger("docs", 300);
    try (var s = Env.open(Env.home())) {
      for (int i = 0; i < docs; i++) { var d = new SolrInputDocument(); d.addField("id", "p" + i); s.add("c1", d); }
      s.commit("c1");
      ExecutorService ex = Executors.newFixedThreadPool(8); CyclicBarrier b = new CyclicBarrier(8); List<Future<?>> fs = new ArrayList<>();
      for (int t = 0; t < 8; t++) { final int me = t; fs.add(ex.submit(() -> { b.await();
        for (int i = 0; i < docs; i++) { var u = new SolrInputDocument(); u.addField("id", "p" + i);
          if (me % 2 == 0) u.addField("n", Map.of("set", (long) i)); else u.addField("t", Map.of("set", "v" + i));
          if (me >= 4 && i % 50 == 0) s.commit("c1", true, true, true);
          s.add("c1", u); }
        return null; })); }
      for (var f : fs) f.get(120, TimeUnit.SECONDS); ex.shutdownNow(); s.commit("c1");
      int lost = 0;
      for (int i = 0; i < docs; i++) { SolrDocument d = s.getById("c1", "p" + i);
        if (!Objects.equals(d.getFieldValue("n"), (long) i) || !("v" + i).equals(String.valueOf(d.getFieldValue("t")))) lost++; }
      System.out.println("Stress3 docs=" + docs + " withLostField=" + lost);
    }
  }
}
