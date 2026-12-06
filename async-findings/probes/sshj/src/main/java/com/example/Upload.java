package com.example;


import java.nio.file.Files;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Random;
import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.sftp.OpenMode;

/**
 * Uploads over SFTP while the server asks for new keys every {@code -Drekey} bytes (0: the server default, which this
 * upload does not reach: the control). Reports the longest single write and whether the file arrived intact.
 * {@code -Dmegabytes=20 -Drekey=1048576}
 */
public final class Upload {
    public static void main(String[] args) throws Exception {
        System.out.println("RESULT " + run(Integer.getInteger("megabytes", 20), Long.getLong("rekey", 1L << 20)));
        System.exit(0);
    }

    public static String run(int megabytes, long rekey) throws Exception {
        try (var server = new Ssh(rekey); SSHClient ssh = server.client(); var sftp = ssh.newSFTPClient()) {
            var chunk = new byte[32 * 1024];
            var random = new Random(1);
            var sent = java.security.MessageDigest.getInstance("SHA-256");
            long longest = 0;
            long start = System.nanoTime();
            long written = 0;
            String failure = "none";
            try (var file = sftp.open("/data.bin", EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.TRUNC))) {
                for (; written < megabytes * 1024L * 1024; written += chunk.length) {
                    random.nextBytes(chunk);
                    long before = System.nanoTime();
                    file.write(written, chunk, 0, chunk.length);
                    longest = Math.max(longest, System.nanoTime() - before);
                    sent.update(chunk);
                    if (System.nanoTime() - start > 200_000_000_000L) break;
                }
            } catch (Exception e) {
                failure = e.toString();
            }
            long millis = (System.nanoTime() - start) / 1_000_000;
            var path = server.root.resolve("data.bin");
            boolean intact = Files.exists(path) && Arrays.equals(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)), sent.digest());
            return megabytes + " MB upload, server rekey limit " + rekey + ": wrote " + written / (1024 * 1024) + " MB in " + millis + " ms, longest write "
                    + longest / 1_000_000 + " ms, key exchanges " + server.keyExchanges + ", file intact " + intact + ", failure " + failure;
        }
    }
}
