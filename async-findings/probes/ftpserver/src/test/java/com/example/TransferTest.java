package com.example;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.commons.net.ftp.FTP;
import org.apache.commons.net.ftp.FTPClient;
import org.apache.ftpserver.FtpServer;
import org.apache.ftpserver.FtpServerFactory;
import org.apache.ftpserver.ftplet.Authority;
import org.apache.ftpserver.listener.ListenerFactory;
import org.apache.ftpserver.usermanager.impl.BaseUser;
import org.apache.ftpserver.usermanager.impl.WritePermission;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** Eight workers each log in, store and retrieve one 32 KB file against one embedded FtpServer. No assertion; round trips counted. */
class TransferTest {
    static FtpServer server;
    static int port;
    static final AtomicInteger seq = new AtomicInteger();
    static final AtomicLong ok = new AtomicLong(), wrong = new AtomicLong(), failed = new AtomicLong();

    @BeforeAll
    static void start() throws Exception {
        var home = Files.createTempDirectory("ftpt");
        try (var s = new java.net.ServerSocket(0)) { port = s.getLocalPort(); }
        var lf = new ListenerFactory(); lf.setPort(port);
        var sf = new FtpServerFactory(); sf.addListener("default", lf.createListener());
        var cc = new org.apache.ftpserver.ConnectionConfigFactory(); cc.setMaxLogins(1000); sf.setConnectionConfig(cc.createConnectionConfig());
        var user = new BaseUser(); user.setName("u"); user.setPassword("p"); user.setHomeDirectory(home.toString());
        user.setAuthorities(List.of((Authority) new WritePermission()));
        sf.getUserManager().save(user);
        server = sf.createServer(); server.start();
    }

    @AsyncTest(threads = 8, invocations = 60, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void roundTrip() {
        var c = new FTPClient();
        try {
            c.connect("127.0.0.1", port);
            c.login("u", "p"); c.setFileType(FTP.BINARY_FILE_TYPE); c.enterLocalPassiveMode();
            int n = seq.incrementAndGet();
            var data = new byte[32 * 1024]; new Random(n).nextBytes(data);
            var out = new ByteArrayOutputStream();
            if (c.storeFile("f" + n, new ByteArrayInputStream(data)) && c.retrieveFile("f" + n, out) && Arrays.equals(out.toByteArray(), data)) ok.incrementAndGet(); else wrong.incrementAndGet();
        } catch (Exception e) { failed.incrementAndGet(); }
        finally { try { c.disconnect(); } catch (Exception ignore) { } }
    }

    @AfterAll
    static void report() { server.stop(); System.out.println("RESULT ok=" + ok + " different=" + wrong + " exceptions=" + failed); }
}
