package com.example;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import org.apache.commons.net.telnet.TelnetClient;

/** A reader blocked in TelnetClient's input stream while another thread disconnects (or interrupts it); the reader must return within 5 s. */
public final class TelClose {
    public static void main(String[] args) throws Exception {
        int trials = Integer.getInteger("per", 100); boolean interrupt = Boolean.getBoolean("interrupt");
        var ss = new ServerSocket(0, 1024); var keep = new CopyOnWriteArrayList<Socket>();
        new Thread(() -> { try { while (true) keep.add(ss.accept()); } catch (IOException ignore) { } }) {{ setDaemon(true); }}.start();
        var outcomes = new TreeMap<String, Integer>(); int hangs = 0;
        for (int i = 0; i < trials; i++) {
            var c = new TelnetClient(); c.connect("127.0.0.1", ss.getLocalPort());
            var in = c.getInputStream(); var res = new CompletableFuture<String>(); var flag = new boolean[1];
            var t = new Thread(() -> { String o; try { o = "read=" + in.read(); } catch (Throwable e) { o = e.getClass().getSimpleName(); } flag[0] = Thread.currentThread().isInterrupted(); res.complete(o); });
            t.start(); Thread.sleep(20 + i % 7);
            if (interrupt) t.interrupt(); else c.disconnect();
            String r; try { r = res.get(5, TimeUnit.SECONDS); } catch (TimeoutException e) { r = "HANG"; hangs++; }
            outcomes.merge(r + (interrupt ? " flagRestored=" + flag[0] : ""), 1, Integer::sum);
            try { c.disconnect(); } catch (Exception ignore) { }
        }
        System.out.println("RESULT telclose " + (interrupt ? "interrupt" : "disconnect") + " x" + trials + ": " + outcomes + " hangs " + hangs);
        System.exit(0);
    }
}
