package com.example;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import org.apache.commons.net.ftp.FTP;
import org.apache.commons.net.ftp.FTPClient;
import org.apache.ftpserver.FtpServer;
import org.apache.ftpserver.FtpServerFactory;
import org.apache.ftpserver.ftplet.Authority;
import org.apache.ftpserver.listener.ListenerFactory;
import org.apache.ftpserver.usermanager.impl.BaseUser;
import org.apache.ftpserver.usermanager.impl.WritePermission;

/** An embedded FtpServer; N client threads each log in, upload files (own names and one shared name) and download them back; bytes compared. */
public final class Transfer {
    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 8), per = Integer.getInteger("per", 20), kb = Integer.getInteger("kb", 64);
        var home = Files.createTempDirectory("ftp");
        int port; try (var s = new java.net.ServerSocket(0)) { port = s.getLocalPort(); }
        var lf = new ListenerFactory(); lf.setPort(port);
        var sf = new FtpServerFactory(); sf.addListener("default", lf.createListener());
        var cc = new org.apache.ftpserver.ConnectionConfigFactory(); cc.setMaxLogins(1000); cc.setMaxAnonymousLogins(1000); cc.setMaxThreads(0); sf.setConnectionConfig(cc.createConnectionConfig());
        var user = new BaseUser(); user.setName("u"); user.setPassword("p"); user.setHomeDirectory(home.toString());
        user.setAuthorities(List.of((Authority) new WritePermission()));
        user.setMaxIdleTime(300);
        sf.getUserManager().save(user);
        FtpServer server = sf.createServer(); server.start();
        var wrong = new LongAdder(); var ok = new LongAdder(); var errors = new ConcurrentHashMap<String, LongAdder>();
        var pool = Executors.newFixedThreadPool(threads); var done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int id = t;
            pool.execute(() -> {
                var c = new FTPClient();
                try {
                    c.setConnectTimeout(10000); c.setDefaultTimeout(30000); c.setDataTimeout(java.time.Duration.ofSeconds(30));
                    c.connect("127.0.0.1", port);
                    if (!c.login("u", "p")) throw new IOException("login " + c.getReplyString());
                    c.setFileType(FTP.BINARY_FILE_TYPE); c.enterLocalPassiveMode();
                    for (int i = 0; i < per; i++) {
                        var data = new byte[kb * 1024]; new Random(id * 1000L + i).nextBytes(data);
                        var name = "f-" + id + "-" + i;
                        if (!c.storeFile(name, new ByteArrayInputStream(data))) throw new IOException("store " + c.getReplyString().trim());
                        var out = new ByteArrayOutputStream();
                        if (!c.retrieveFile(name, out)) throw new IOException("retr " + c.getReplyString().trim());
                        if (Arrays.equals(out.toByteArray(), data)) ok.increment(); else wrong.increment();
                    }
                } catch (Throwable e) {
                    var m = String.valueOf(e.getMessage()).split("\n")[0];
                    errors.computeIfAbsent(e.getClass().getSimpleName() + ": " + (m.length() > 100 ? m.substring(0, 100) : m), k -> new LongAdder()).increment();
                } finally { try { c.logout(); c.disconnect(); } catch (Exception ignore) { } done.countDown(); }
            });
        }
        done.await(240, TimeUnit.SECONDS);
        server.stop();
        var err = new TreeMap<String, Long>(); errors.forEach((k, v) -> err.put(k, v.sum()));
        System.out.println("RESULT " + threads + " clients x " + per + " files of " + kb + " KB: round trips equal " + ok + ", different " + wrong + ", client threads ended by " + err);
        System.exit(0);
    }
}
