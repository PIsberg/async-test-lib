package com.example;

import java.io.InputStream;
import java.nio.file.Files;
import java.util.EnumSet;
import java.util.Random;
import java.util.concurrent.atomic.LongAdder;
import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.sftp.OpenMode;
import net.schmizz.sshj.sftp.RemoteFile;

/**
 * One thread downloads over SFTP with read-ahead while another calls the public {@code SSHClient.rekey()}.
 * {@code -Drekeys=0} is the control. {@code -Dtrials=10 -Drekeys=20 -Dmegabytes=16}
 */
public final class Rekey {
    public static void main(String[] args) throws Exception {
        System.out.println("RESULT " + run(Integer.getInteger("trials", 10), Integer.getInteger("rekeys", 20), Integer.getInteger("megabytes", 16)));
        System.exit(0);
    }

    public static String run(int trials, int rekeys, int megabytes) throws Exception {
        int ok = 0;
        var failures = new java.util.TreeMap<String, Integer>();
        long done = 0, longest = 0;
        try (var server = new Ssh(0)) {
            var data = new byte[megabytes * 1024 * 1024];
            new Random(1).nextBytes(data);
            Files.write(server.root.resolve("big.bin"), data);
            for (int trial = 0; trial < trials; trial++) {
                var ssh = server.client();
                long start = System.nanoTime();
                var count = new LongAdder();
                try (var sftp = ssh.newSFTPClient(); var file = sftp.open("/big.bin", EnumSet.of(OpenMode.READ))) {
                    var rekeyer = new Thread(() -> {
                        try {
                            for (int i = 0; i < rekeys && count.sum() < data.length; i++) {
                                Thread.sleep(5);
                                ssh.rekey();
                            }
                        } catch (Exception e) {
                            // the download reports it
                        }
                    });
                    rekeyer.setDaemon(true);
                    try (InputStream in = file.new ReadAheadRemoteFileInputStream(32)) {
                        var buf = new byte[32 * 1024];
                        rekeyer.start();
                        int n;
                        int i = 0;
                        boolean same = true;
                        while ((n = in.read(buf)) != -1) {
                            same &= java.util.Arrays.equals(buf, 0, n, data, i, i + n);
                            i += n;
                            count.add(n);
                        }
                        if (same && i == data.length) ok++;
                        else failures.merge("wrong data, " + i + " bytes", 1, Integer::sum);
                    }
                    rekeyer.join(60_000);
                } catch (Exception e) {
                    String m = e.getClass().getSimpleName() + ": " + e.getMessage();
                    failures.merge(m.length() > 120 ? m.substring(0, 120) : m, 1, Integer::sum);
                } finally {
                    longest = Math.max(longest, (System.nanoTime() - start) / 1_000_000);
                    var closer = new Thread(() -> {
                        try {
                            ssh.disconnect();
                        } catch (Exception ignored) {
                            // already broken
                        }
                    });
                    closer.setDaemon(true);
                    closer.start();
                    closer.join(5_000);
                }
                done++;
                if (failures.values().stream().mapToInt(Integer::intValue).sum() >= 3) break;
            }
        }
        return trials + " trials of a " + megabytes + " MB download, up to " + rekeys + " rekey() calls each: run " + done + ", complete " + ok + ", longest trial " + longest + " ms, failures " + failures;
    }
}
