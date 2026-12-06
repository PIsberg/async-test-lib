package com.example;

import jakarta.ws.rs.client.*;
import java.util.concurrent.atomic.*;
import org.glassfish.grizzly.http.server.HttpServer;
import org.junit.jupiter.api.*;
import se.deversity.asynctest.AsyncTest;

/** One shared Client and WebTarget, eight workers; AsyncResponse resume() races a 20 ms timeout. */
class AsyncRaceTest {
    static HttpServer srv; static Client c; static WebTarget t;
    static final AtomicInteger seq = new AtomicInteger();
    static final AtomicLong ok = new AtomicLong(), timeout = new AtomicLong(), mismatch = new AtomicLong(), failed = new AtomicLong(), echoBad = new AtomicLong();

    @BeforeAll static void start() { srv = Srv.start(18092); c = ClientBuilder.newClient(); t = c.target("http://127.0.0.1:18092"); }

    @AsyncTest(threads = 8, invocations = 150, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void race() {
        String n = "r" + seq.getAndIncrement();
        try {
            if (!n.equals(t.path("echo").path(n).request().get(String.class))) echoBad.incrementAndGet();
            try (var r = t.path("async").path(n).queryParam("d", 17 + (seq.get() % 7)).request().get()) {
                String b = r.readEntity(String.class); int st = r.getStatus();
                Thread.sleep(2); Boolean rr = Srv.resumeResult.get(n);
                boolean gotOk = st == 200 && b.equals("ok:" + n), gotTo = st == 503 && b.equals("timeout:" + n);
                if (gotOk) ok.incrementAndGet(); else if (gotTo) timeout.incrementAndGet(); else failed.incrementAndGet();
                if ((gotOk && Boolean.FALSE.equals(rr)) || (gotTo && Boolean.TRUE.equals(rr))) mismatch.incrementAndGet();
            }
        } catch (Exception e) { failed.incrementAndGet(); }
    }

    @AfterAll static void report() { System.out.println("RESULT async ok=" + ok + " timeout=" + timeout + " mismatch=" + mismatch + " failed=" + failed + " echoWrong=" + echoBad); c.close(); srv.shutdownNow(); }
}
