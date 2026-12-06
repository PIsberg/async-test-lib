package com.example;

import java.security.MessageDigest;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.sftp.OpenMode;

/**
 * Several threads upload their own file through one SSH connection while the server asks for new keys every
 * {@code -Drekey} bytes. {@code -Drekey=0} (server default, not reached) and {@code -Dthreads=1} are the controls.
 */
public final class Parallel {
    public static void main(String[] args) throws Exception {
        System.out.println("RESULT " + run(Integer.getInteger("threads", 8), Integer.getInteger("megabytes", 8), Long.getLong("rekey", 1L << 20)));
        System.exit(0);
    }

    public static String run(int threads, int megabytes, long rekey) throws Exception {
        try (var server = new Ssh(rekey); SSHClient ssh = server.client()) {
            var longest = new AtomicLong();
            var stalls = new LongAdder();
            var intact = new LongAdder();
            Map<String, LongAdder> failures = new ConcurrentHashMap<>();
            var workers = new Thread[threads];
            long start = System.nanoTime();
            for (int t = 0; t < threads; t++) {
                int id = t;
                workers[t] = new Thread(() -> {
                    try (var sftp = ssh.newSFTPClient()) {
                        var chunk = new byte[32 * 1024];
                        var random = new Random(id);
                        var sent = MessageDigest.getInstance("SHA-256");
                        try (var file = sftp.open("/data" + id + ".bin", EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.TRUNC))) {
                            for (long written = 0; written < megabytes * 1024L * 1024; written += chunk.length) {
                                if (System.nanoTime() - start > 150_000_000_000L) throw new IllegalStateException("gave up after 150 s");
                                random.nextBytes(chunk);
                                long before = System.nanoTime();
                                file.write(written, chunk, 0, chunk.length);
                                long took = System.nanoTime() - before;
                                longest.accumulateAndGet(took, Math::max);
                                if (took > 5_000_000_000L) stalls.increment();
                                sent.update(chunk);
                            }
                        }
                        if (Arrays.equals(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(server.root.resolve("data" + id + ".bin"))), sent.digest()))
                            intact.increment();
                    } catch (Exception e) {
                        failures.computeIfAbsent(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()), k -> new LongAdder()).increment();
                    }
                });
                workers[t].start();
            }
            for (var w : workers) w.join();
            return threads + " threads x " + megabytes + " MB, server rekey limit " + rekey + ": " + (System.nanoTime() - start) / 1_000_000 + " ms, longest write "
                    + longest.get() / 1_000_000 + " ms, writes over 5 s " + stalls + ", key exchanges " + server.keyExchanges + ", files intact " + intact + " of "
                    + threads + ", still connected " + ssh.isConnected() + ", failures " + failures;
        }
    }
}
