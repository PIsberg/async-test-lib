package com.example;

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

/** One worker downloads 16 MB over SFTP while the other calls rekey() on the same client. No assertion; results counted. */
class RekeyTest {
    static final Ssh server;
    static final LongAdder complete = new LongAdder();
    static final LongAdder failed = new LongAdder();

    static {
        try {
            server = new Ssh(0);
            Files.write(server.root.resolve("big.bin"), new byte[16 * 1024 * 1024]);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private SSHClient ssh;
    private final AtomicInteger roles = new AtomicInteger();
    private volatile boolean downloading;

    @BeforeEachInvocation
    void connect() throws java.io.IOException {
        ssh = server.client();
        roles.set(0);
        downloading = true;
    }

    @AsyncTest(threads = 2, invocations = 8, detectAll = true, timeoutMs = 500_000, useVirtualThreads = false)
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
                // counted by the downloader
            }
        }
    }

    @AfterAll
    static void report() throws java.io.IOException {
        System.out.println("RESULT downloads complete=" + complete + " failed=" + failed);
        server.close();
    }
}
