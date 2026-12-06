package com.example;

import java.nio.file.Files;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Random;
import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.sftp.OpenMode;

/** The upload direction of {@link Rekey}: one thread uploads 8 MB while another calls rekey(). */
public final class UploadRekey {
    public static void main(String[] args) throws Exception {
        int trials = Integer.getInteger("trials", 10);
        int ok = 0, run = 0;
        String failure = "none";
        try (var server = new Ssh(0)) {
            while (run < trials && failure.equals("none")) {
                run++;
                var ssh = server.client();
                try (var sftp = ssh.newSFTPClient(); var file = sftp.open("/up.bin", EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.TRUNC))) {
                    var rekeyer = new Thread(() -> {
                        try {
                            for (int i = 0; i < 20; i++) {
                                Thread.sleep(5);
                                ssh.rekey();
                            }
                        } catch (Exception ignored) {
                            // the upload reports it
                        }
                    });
                    rekeyer.setDaemon(true);
                    var data = new byte[8 * 1024 * 1024];
                    new Random(run).nextBytes(data);
                    rekeyer.start();
                    for (int at = 0; at < data.length; at += 32 * 1024) file.write(at, data, at, 32 * 1024);
                    rekeyer.join(60_000);
                    if (Arrays.equals(data, Files.readAllBytes(server.root.resolve("up.bin")))) ok++;
                } catch (Exception e) {
                    failure = e.toString();
                }
            }
        }
        System.out.println("RESULT upload 8 MB with 20 rekey() calls: trials run " + run + ", complete " + ok + ", first failure " + failure);
        System.exit(0);
    }
}
