package com.example;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.commons.net.telnet.TelnetClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** Eight workers each connect a TelnetClient to a server that writes 16 KB at accept time and read to EOF. */
class TelnetTest {
    static ServerSocket ss;
    static final AtomicLong complete = new AtomicLong(), shortRead = new AtomicLong(), failed = new AtomicLong();

    @BeforeAll
    static void start() throws Exception {
        ss = new ServerSocket(0, 256);
        var burst = new byte[16 * 1024]; Arrays.fill(burst, (byte) 'a');
        var t = new Thread(() -> { try { while (true) { var s = ss.accept(); var w = new Thread(() -> { try (s) { s.getOutputStream().write(burst); s.shutdownOutput(); s.getInputStream().read(); } catch (IOException ignore) { } }); w.setDaemon(true); w.start(); } } catch (IOException ignore) { } });
        t.setDaemon(true); t.start();
    }

    @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void read() {
        var c = new TelnetClient();
        try {
            c.connect("127.0.0.1", ss.getLocalPort());
            var in = c.getInputStream(); long got = 0; var buf = new byte[4096]; int r;
            while ((r = in.read(buf)) >= 0) got += r;
            if (got == 16 * 1024) complete.incrementAndGet(); else shortRead.incrementAndGet();
        } catch (Exception e) { failed.incrementAndGet(); }
        finally { try { c.disconnect(); } catch (Exception ignore) { } }
    }

    @AfterAll
    static void report() throws Exception { ss.close(); System.out.println("RESULT complete=" + complete + " short=" + shortRead + " exceptions=" + failed); }
}
