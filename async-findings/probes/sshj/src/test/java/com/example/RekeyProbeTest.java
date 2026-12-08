package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.InputStream;
import java.nio.file.Files;
import java.util.EnumSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.sftp.OpenMode;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * Each round opens one client; one thread downloads 16 MB over SFTP with read-ahead while the other calls rekey() on the
 * same client, up to 20 times. Every download must complete. Fails on 0.41.2 (the download times out after 30 s).
 */
class RekeyProbeTest {
    static final Ssh server;
    static final LongAdder complete = new LongAdder(), failed = new LongAdder();
    static volatile String firstFailure;

    static {
        try {
            server = new Ssh(0);
            Files.write(server.root.resolve("big.bin"), new byte[16 * 1024 * 1024]);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static volatile SSHClient ssh;
    private static final AtomicInteger roles = new AtomicInteger();
    private static volatile boolean downloading;

    @BeforeEachInvocation
    void connect() throws java.io.IOException {
        ssh = server.client();
        roles.set(0);
        downloading = true;
    }

    @AsyncTest(threads = 2, invocations = 8, timeoutMs = 500_000, useVirtualThreads = false)
    void downloadWhileRekeying() throws Exception {
        SSHClient client = ssh;
        if (roles.getAndIncrement() == 0) {
            try (var sftp = client.newSFTPClient(); var file = sftp.open("/big.bin", EnumSet.of(OpenMode.READ));
                    InputStream in = file.new ReadAheadRemoteFileInputStream(32)) {
                var buf = new byte[32 * 1024];
                while (in.read(buf) != -1) {
                }
                complete.increment();
            } catch (Exception e) {
                failed.increment();
                if (firstFailure == null) firstFailure = String.valueOf(e);
            } finally {
                downloading = false;
            }
        } else {
            try {
                for (int i = 0; i < 20 && downloading; i++) {
                    Thread.sleep(5);
                    client.rekey();
                }
            } catch (java.io.IOException e) {
                // the downloader reports the failure
            }
        }
    }

    @AfterAll
    static void verify() throws java.io.IOException {
        System.out.println("RESULT downloads complete=" + complete + " failed=" + failed + " first failure=" + firstFailure);
        server.close();
        assertEquals(0, failed.sum(), "downloads that failed while the client rekeyed");
    }
}
