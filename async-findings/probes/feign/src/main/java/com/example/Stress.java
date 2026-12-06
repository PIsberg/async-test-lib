package com.example;

import feign.AsyncFeign;
import feign.Client;
import feign.Feign;
import feign.Request;
import feign.RequestInterceptor;
import feign.Retryer;
import feign.http2client.Http2Client;
import feign.okhttp.OkHttpClient;
import feign.querymap.BeanQueryMapEncoder;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Agent-free stress: java -Dclient=default|java11|okhttp -Dthreads=16 -Dper=300 com.example.Stress */
public final class Stress {
  public static class Bean { private final String a; private final int b; public Bean(String a, int b) { this.a = a; this.b = b; } public String getA() { return a; } public int getB() { return b; } }
  public static class Bean2 { public String getZ() { return "z"; } }

  public static final feign.codec.ErrorDecoder RETRY_503 = (key, resp) -> resp.status() == 503
      ? new feign.RetryableException(503, "503", resp.request().httpMethod(), (Long) null, resp.request())
      : feign.FeignException.errorStatus(key, resp);

  static Client client(String kind) {
    switch (kind) {
      case "java11": return new Http2Client();
      case "okhttp": return new OkHttpClient();
      default: return new Client.Default(null, null);
    }
  }

  public static Api build(String kind, boolean bean) {
    Feign.Builder b = Feign.builder().client(client(kind))
        .options(new Request.Options(5, TimeUnit.SECONDS, 10, TimeUnit.SECONDS, true))
        .retryer(new Retryer.Default(5, 20, 4)).errorDecoder(RETRY_503);
    if (bean) b.queryMapEncoder(new BeanQueryMapEncoder());
    return b.requestInterceptor(t -> t.header("X-Extra", "e")).target(Api.class, SrvHolder.url);
  }

  static final class SrvHolder { static volatile String url; }

  public static int run(String kind, int threads, int per, boolean bean) throws Exception {
    try (Srv s = new Srv()) {
      SrvHolder.url = s.url();
      Api api = build(kind, bean);
      ExecutorService ex = Executors.newFixedThreadPool(threads);
      CyclicBarrier bar = new CyclicBarrier(threads);
      AtomicInteger bad = new AtomicInteger(), ok = new AtomicInteger(), err = new AtomicInteger();
      List<Future<?>> fs = new ArrayList<>();
      for (int t = 0; t < threads; t++) {
        final int tt = t;
        fs.add(ex.submit(() -> {
          try { bar.await(); } catch (Exception e) { return; }
          for (int i = 0; i < per; i++) {
            String id = tt + "-" + i;
            try {
              String r;
              String want;
              switch (i % 4) {
                case 0: r = api.get(id, "v" + id); want = "/echo/" + id + "|q=v" + id + "|" + id + "|"; break;
                case 1: r = api.post(id, "body" + id); want = "/echo/" + id + "|null|" + id + "|body" + id; break;
                case 2:
                  if (bean) { r = api.bean(id, i % 8 == 2 ? new Bean("x" + id, i) : new Bean2()); want = null; }
                  else { r = api.flaky(id); want = "/flaky/" + id + "|null|" + id + "|"; }
                  break;
                default: r = api.flaky(id); want = "/flaky/" + id + "|null|" + id + "|"; break;
              }
              if (want == null) {
                if (!r.startsWith("/echo/" + id + "|")) bad.incrementAndGet();
                else if (i % 8 == 2 && !(r.contains("a=x" + id) && r.contains("b=" + i))) bad.incrementAndGet();
                else if (i % 8 != 2 && !r.contains("z=z")) bad.incrementAndGet();
                else ok.incrementAndGet();
              } else if (r.equals(want)) ok.incrementAndGet(); else { bad.incrementAndGet(); if (bad.get() < 5) System.out.println("MISMATCH want=" + want + " got=" + r); }
            } catch (Throwable e) { if (err.incrementAndGet() < 4) System.out.println("ERR " + e); }
          }
        }));
      }
      for (Future<?> f : fs) f.get();
      ex.shutdownNow();
      System.out.println(kind + " bean=" + bean + " ok=" + ok + " bad=" + bad + " err=" + err + " of " + (threads * per));
      return bad.get() + err.get();
    }
  }

  public static void main(String[] a) throws Exception {
    int threads = Integer.getInteger("threads", 16), per = Integer.getInteger("per", 200);
    for (String kind : System.getProperty("client", "default,java11,okhttp").split(",")) {
      run(kind, threads, per, false);
      run(kind, threads, per, true);
    }
    System.exit(0);
  }
}
