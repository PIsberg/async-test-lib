package com.example;
import io.helidon.webclient.api.WebClient;
/** Keep-alive connections that are pooled, then dropped with their client: does Helidon's per-connection idle monitor executor stay reachable? */
final class Idle {
  public static void main(String[] a) throws Exception {
    int n = Integer.getInteger("n", 5000);
    try (Srv s = new Srv()) {
      for (int i = 0; i < n; i++) {
        WebClient c = s.client();
        c.get("/echo/" + i).requestEntity(String.class);   // connection goes back to the pool: idle() starts the monitor
        c.get("/echo/" + i).requestEntity(String.class);
        c.closeResource();
        if (i % 1000 == 999) { System.gc(); Thread.sleep(200); System.out.println("after " + (i + 1) + " clients, used heap MB=" + (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / 1_000_000 + " threads=" + Thread.getAllStackTraces().size()); }
      }
      System.out.println("PID " + ProcessHandle.current().pid());
      Thread.sleep(Long.getLong("hold", 0));
    }
  }
}
