package com.example;

import com.jcraft.jsch.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;

/** Embedded SSHD with SFTP; N threads each open an sftp channel on ONE shared JSch session, put a file of random bytes, get it back, compare. */
public final class Sftp {
    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 8), per = Integer.getInteger("per", 40), kb = Integer.getInteger("kb", 256);
        var home = Files.createTempDirectory("sftp");
        var sshd = SshServer.setUpDefaultServer(); sshd.setPort(0);
        sshd.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(Files.createTempFile("hk", ".ser")));
        sshd.setPasswordAuthenticator((u, p, s) -> true);
        sshd.setFileSystemFactory(new VirtualFileSystemFactory(home));
        sshd.setSubsystemFactories(List.of(new SftpSubsystemFactory()));
        sshd.start(); int port = sshd.getPort();
        var s = new JSch().getSession("u", "127.0.0.1", port); s.setPassword("p"); s.setConfig("StrictHostKeyChecking", "no"); s.connect(10000);
        var ok = new LongAdder(); var wrong = new LongAdder(); var errors = new ConcurrentHashMap<String, LongAdder>();
        var pool = Executors.newFixedThreadPool(threads); var done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int id = t;
            pool.execute(() -> {
                try {
                    for (int i = 0; i < per; i++) {
                        ChannelSftp c = null;
                        try {
                            c = (ChannelSftp) s.openChannel("sftp"); c.connect(10000);
                            var data = new byte[kb * 1024]; new java.util.Random(id * 1000L + i).nextBytes(data);
                            var name = "f" + id + "_" + i;
                            c.put(new ByteArrayInputStream(data), name);
                            var out = new ByteArrayOutputStream(); c.get(name, out);
                            if (Arrays.equals(out.toByteArray(), data)) ok.increment(); else wrong.increment();
                        } catch (Throwable e) { errors.computeIfAbsent(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).split("\n")[0], k -> new LongAdder()).increment(); }
                        finally { if (c != null) c.disconnect(); }
                    }
                } finally { done.countDown(); }
            });
        }
        done.await(300, TimeUnit.SECONDS);
        var err = new TreeMap<String, Long>(); errors.forEach((k, v) -> err.put(k, v.sum()));
        System.out.println("RESULT sftp over one shared session, " + threads + " threads x " + per + " files of " + kb + " KB: equal " + ok + ", different " + wrong + ", errors " + err);
        System.exit(0);
    }
}
