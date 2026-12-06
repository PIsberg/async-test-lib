package com.example;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.commons.net.telnet.TelnetClient;

/**
 * A server that writes a burst of N bytes the moment a connection is accepted; many TelnetClient instances connect at once and read
 * until EOF. Every client must see exactly N bytes. TelnetInputStream queues 2,049 chars, and its reader thread is started before
 * the flag that lets it wait on a full queue is set.
 */
public final class Tel {
    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 16), per = Integer.getInteger("per", 200), n = Integer.getInteger("bytes", 65536);
        byte[] burst = new byte[n]; Arrays.fill(burst, (byte) 'a');
        var ss = new ServerSocket(0, 1024); int port = ss.getLocalPort();
        var srv = Executors.newCachedThreadPool(r -> { var t = new Thread(r); t.setDaemon(true); return t; });
        srv.execute(() -> { try { while (true) { var s = ss.accept(); srv.execute(() -> { try (s) { s.getOutputStream().write(burst); s.shutdownOutput(); s.getInputStream().read(); } catch (IOException ignore) { } }); } } catch (IOException ignore) { } });
        var ok = new LongAdder(); var shortRead = new LongAdder(); var errors = new ConcurrentHashMap<String, LongAdder>(); var worst = new AtomicLong(n);
        var pool = Executors.newFixedThreadPool(threads); var latch = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) pool.execute(() -> {
            try {
                for (int i = 0; i < per; i++) {
                    var c = new TelnetClient();
                    try {
                        c.setConnectTimeout(10000); c.connect("127.0.0.1", port);
                        var in = c.getInputStream(); long got = 0; byte[] buf = new byte[4096]; int r;
                        while ((r = in.read(buf)) >= 0) got += r;
                        if (got == n) ok.increment(); else { shortRead.increment(); worst.accumulateAndGet(got, Math::min); }
                    } catch (Throwable e) { errors.computeIfAbsent(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).split("\n")[0], k -> new LongAdder()).increment(); }
                    finally { try { c.disconnect(); } catch (Exception ignore) { } }
                }
            } finally { latch.countDown(); }
        });
        if (!latch.await(300, TimeUnit.SECONDS)) System.out.println("RESULT HANG");
        System.out.println("RESULT telnet " + threads + "x" + per + " bursts of " + n + " bytes: complete " + ok + ", short " + shortRead + " (fewest bytes " + worst + "), errors " + errors);
        System.exit(0);
    }
}
