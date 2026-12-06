package com.example;

import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import org.apache.commons.net.ftp.*;

/** commons-net FTPClient scenarios against an embedded FtpServer; mode chosen with -Dmode=list|abort|keepalive|disconnect|interrupt. */
public final class Ftp {
    static FTPClient login(int port) throws IOException {
        var c = new FTPClient();
        c.setConnectTimeout(10000); c.setDefaultTimeout(30000); c.setDataTimeout(Duration.ofSeconds(30));
        c.connect("127.0.0.1", port);
        if (!c.login("u", "p")) throw new IOException("login");
        c.setFileType(FTP.BINARY_FILE_TYPE); c.enterLocalPassiveMode();
        return c;
    }

    /** An OutputStream that sleeps per write, to keep a transfer in flight. */
    static final class Slow extends OutputStream {
        final long ms; long n;
        Slow(long ms) { this.ms = ms; }
        @Override public void write(int b) { n++; }
        @Override public void write(byte[] b, int o, int l) throws IOException {
            n += l;
            try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new InterruptedIOException("sink"); }
        }
    }

    public static void main(String[] args) throws Exception {
        String mode = System.getProperty("mode", "list");
        int threads = Integer.getInteger("threads", 8), per = Integer.getInteger("per", 50);
        try (var srv = new Srv()) {
            var big = new byte[Integer.getInteger("mb", 32) << 20]; new Random(1).nextBytes(big);
            Files.write(srv.home.resolve("big.bin"), big);
            for (int i = 0; i < 20; i++) {
                var f = srv.home.resolve("file" + i + ".txt");
                Files.writeString(f, "x".repeat(i * 10));
                Files.setLastModifiedTime(f, java.nio.file.attribute.FileTime.fromMillis(1_600_000_000_000L + i * 86_400_000L));
            }
            switch (mode) {
                case "list" -> list(srv.port, threads, per);
                case "abort" -> abort(srv.port, threads, per);
                case "keepalive" -> keepalive(srv.port);
                case "disconnect" -> disconnect(srv.port);
                case "interrupt" -> interrupt(srv.port);
                default -> throw new IllegalArgumentException(mode);
            }
        }
        System.exit(0);
    }

    /** Separate clients list the same directory and read modification times; each result is compared with the first. */
    static void list(int port, int threads, int per) throws Exception {
        var wrong = new LongAdder(); var ok = new LongAdder(); var err = new ConcurrentHashMap<String, LongAdder>();
        List<String> expected; long expMtime;
        try (var c = new AutoClient(login(port))) {
            expected = new ArrayList<>(); for (var f : c.c.listFiles()) expected.add(f.getName() + ":" + f.getSize() + ":" + f.getTimestamp().getTimeInMillis());
            expMtime = c.c.mdtmCalendar("file3.txt").getTimeInMillis();
        }
        Collections.sort(expected);
        run(threads, id -> {
            try (var c = new AutoClient(login(port))) {
                for (int i = 0; i < per; i++) {
                    var got = new ArrayList<String>();
                    for (var f : c.c.listFiles()) got.add(f.getName() + ":" + f.getSize() + ":" + f.getTimestamp().getTimeInMillis());
                    Collections.sort(got);
                    var mls = new ArrayList<String>();
                    for (var f : c.c.mlistDir()) mls.add(f.getName() + ":" + f.getSize());
                    long m = c.c.mdtmCalendar("file3.txt").getTimeInMillis();
                    if (got.equals(expected) && m == expMtime && mls.size() >= 20) ok.increment(); else wrong.increment();
                }
            } catch (Throwable e) { err.computeIfAbsent(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).split("\n")[0], k -> new LongAdder()).increment(); }
        });
        System.out.println("RESULT list " + threads + "x" + per + ": equal " + ok + ", different " + wrong + ", errors " + err);
    }

    record AutoClient(FTPClient c) implements AutoCloseable {
        public void close() { try { c.logout(); } catch (Exception ignore) { } try { c.disconnect(); } catch (Exception ignore) { } }
    }

    static void run(int threads, java.util.function.IntConsumer body) throws Exception {
        var pool = Executors.newFixedThreadPool(threads); var latch = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) { int id = t; pool.execute(() -> { try { body.accept(id); } finally { latch.countDown(); } }); }
        if (!latch.await(300, TimeUnit.SECONDS)) System.out.println("RESULT HANG: workers still running after 300 s");
        pool.shutdownNow();
    }

    /** Start a download, read part of it, abort(), then check the control connection still answers in step (PWD must reply 257). */
    static void abort(int port, int threads, int per) throws Exception {
        var desync = new LongAdder(); var ok = new LongAdder(); var err = new ConcurrentHashMap<String, LongAdder>(); var abortFalse = new LongAdder();
        run(threads, id -> {
            try (var c = new AutoClient(login(port))) {
                for (int i = 0; i < per; i++) {
                    var in = c.c.retrieveFileStream("big.bin");
                    if (in == null) throw new IOException("retr " + c.c.getReplyString().trim());
                    in.readNBytes(64 * 1024 * (1 + i % 4));
                    if (Boolean.getBoolean("closeFirst")) { try { in.close(); } catch (IOException ignore) { } }
                    boolean a = Boolean.getBoolean("noAbort") || c.c.abort();
                    if (!a) abortFalse.increment();
                    try { in.close(); } catch (IOException ignore) { }
                    try { c.c.completePendingCommand(); } catch (IOException ignore) { }
                    String pwd = c.c.printWorkingDirectory();
                    int rc = c.c.getReplyCode();
                    if (pwd != null && rc == 257) ok.increment(); else { desync.increment(); err.computeIfAbsent("desync pwd=" + pwd + " rc=" + rc, k -> new LongAdder()).increment(); c.c.disconnect(); return; }
                }
            } catch (Throwable e) { err.computeIfAbsent(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).split("\n")[0], k -> new LongAdder()).increment(); }
        });
        System.out.println("RESULT abort " + threads + "x" + per + ": pwd in step " + ok + ", out of step " + desync + ", abort() false " + abortFalse + ", errors " + err);
    }

    /** Keep-alive NOOPs while a slow download runs; the next command must still get its own reply. */
    static void keepalive(int port) throws Exception {
        try (var c = new AutoClient(login(port))) {
            c.c.setControlKeepAliveTimeout(Duration.ofSeconds(1));
            c.c.setControlKeepAliveReplyTimeout(Duration.ofMillis(500));
            var sink = new Slow(50);
            long t0 = System.nanoTime();
            boolean r = c.c.retrieveFile("big.bin", sink);
            String pwd = c.c.printWorkingDirectory();
            System.out.println("RESULT keepalive: retrieve=" + r + " bytes=" + sink.n + " in " + (System.nanoTime() - t0) / 1_000_000 + " ms, pwd=" + pwd + " reply=" + c.c.getReplyCode());
        }
    }

    /** One thread downloads into a slow sink; another disconnects the client after 300 ms. Does the downloader return? */
    static void disconnect(int port) throws Exception {
        for (int trial = 0; trial < Integer.getInteger("per", 10); trial++) {
            var c = login(port);
            var done = new CompletableFuture<String>();
            var t = new Thread(() -> { try { done.complete("returned " + c.retrieveFile("big.bin", new Slow(20))); } catch (Throwable e) { done.complete("threw " + e); } });
            t.start(); Thread.sleep(300);
            c.disconnect();
            String r; try { r = done.get(20, TimeUnit.SECONDS); } catch (TimeoutException e) { r = "HANG 20 s"; }
            System.out.println("trial " + trial + ": " + r);
        }
        System.out.println("RESULT disconnect done");
    }

    /** One thread downloads into a slow sink; the test interrupts it after 300 ms. */
    static void interrupt(int port) throws Exception {
        for (int trial = 0; trial < Integer.getInteger("per", 5); trial++) {
            var c = login(port);
            var done = new CompletableFuture<String>(); var flag = new boolean[1];
            var t = new Thread(() -> { try { done.complete("returned " + c.retrieveFile("big.bin", new Slow(20))); } catch (Throwable e) { done.complete("threw " + e); } flag[0] = Thread.currentThread().isInterrupted(); });
            t.start(); Thread.sleep(300); t.interrupt();
            String r; try { r = done.get(30, TimeUnit.SECONDS); } catch (TimeoutException e) { r = "HANG 30 s"; }
            t.join(2000);
            System.out.println("trial " + trial + ": " + r + " ; flag restored " + flag[0]);
            try { c.disconnect(); } catch (Exception ignore) { }
        }
        System.out.println("RESULT interrupt done");
    }
}
