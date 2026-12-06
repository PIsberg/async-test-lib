package com.example;
import io.helidon.webclient.api.WebClient;
/** Latency of a keep-alive reuse after the connection sat idle in the pool. */
final class Lat {
  public static void main(String[] a) throws Exception {
    try (Srv s = new Srv()) { WebClient c = s.client();
      for (int pause : new int[]{0, 1, 5, 20, 50, 150, 500}) {
        long tot = 0, max = 0; int n = 20;
        for (int i = 0; i < n; i++) { Thread.sleep(pause); long t0 = System.nanoTime(); c.get("/echo/x").requestEntity(String.class); long d = System.nanoTime() - t0; tot += d; max = Math.max(max, d); }
        System.out.println("pause=" + pause + "ms avg=" + tot / n / 1000 + "us max=" + max / 1000 + "us");
      } }
  }
}
