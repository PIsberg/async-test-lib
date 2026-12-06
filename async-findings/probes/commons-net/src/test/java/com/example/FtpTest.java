package com.example;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.commons.net.ftp.FTP;
import org.apache.commons.net.ftp.FTPClient;
import org.apache.commons.net.io.CopyStreamAdapter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** Eight workers each use their own FTPClient: store, list, mdtm, retrieve, with one shared CopyStreamAdapter. No assertion; counts printed. */
class FtpTest {
    static Srv srv;
    static final AtomicInteger seq = new AtomicInteger();
    static final AtomicLong ok = new AtomicLong(), wrong = new AtomicLong(), failed = new AtomicLong(), bytes = new AtomicLong();
    static final CopyStreamAdapter listener = new CopyStreamAdapter();

    @BeforeAll
    static void start() throws Exception {
        srv = new Srv();
        listener.addCopyStreamListener(new org.apache.commons.net.io.CopyStreamListener() {
            public void bytesTransferred(org.apache.commons.net.io.CopyStreamEvent e) { bytes.addAndGet(e.getBytesTransferred()); }
            public void bytesTransferred(long total, int n, long size) { bytes.addAndGet(n); }
        });
    }

    @AsyncTest(threads = 8, invocations = 60, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void roundTrip() {
        var c = new FTPClient();
        try {
            c.setCopyStreamListener(listener);
            c.connect("127.0.0.1", srv.port);
            c.login("u", "p"); c.setFileType(FTP.BINARY_FILE_TYPE); c.enterLocalPassiveMode();
            int n = seq.incrementAndGet();
            var data = new byte[32 * 1024]; new Random(n).nextBytes(data);
            var out = new ByteArrayOutputStream();
            boolean good = c.storeFile("f" + n, new ByteArrayInputStream(data));
            good &= c.listFiles().length > 0 && c.mdtmCalendar("f" + n) != null;
            good &= c.retrieveFile("f" + n, out) && Arrays.equals(out.toByteArray(), data);
            if (good) ok.incrementAndGet(); else wrong.incrementAndGet();
        } catch (Exception e) { failed.incrementAndGet(); }
        finally { try { c.disconnect(); } catch (Exception ignore) { } }
    }

    @AfterAll
    static void report() throws Exception { srv.close(); System.out.println("RESULT ok=" + ok + " different=" + wrong + " exceptions=" + failed + " listenerBytes=" + bytes + " (expected " + (ok.get() + wrong.get()) * 65536L + " when all complete)"); }
}
