package com.example;

import com.jcraft.jsch.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.sshd.common.keyprovider.KeyPairProvider;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.command.Command;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;

/** Embedded Apache SSHD echoes "ok:" + command; N threads open exec channels concurrently, over one shared JSch Session (and over one session each); each reply must carry its own command. */
public final class Exec {
    public static final class Echo implements Command {
        String cmd; OutputStream out; org.apache.sshd.server.ExitCallback cb;
        public Echo(String c) { cmd = c; }
        public void setInputStream(InputStream in) { }
        public void setOutputStream(OutputStream o) { out = o; }
        public void setErrorStream(OutputStream e) { }
        public void setExitCallback(org.apache.sshd.server.ExitCallback c) { cb = c; }
        public void start(org.apache.sshd.server.channel.ChannelSession ch, org.apache.sshd.server.Environment env) throws IOException {
            try { out.write(("ok:" + cmd).getBytes(StandardCharsets.UTF_8)); out.flush(); } finally { cb.onExit(0); }
        }
        public void destroy(org.apache.sshd.server.channel.ChannelSession ch) { }
    }

    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 8), per = Integer.getInteger("per", 300); boolean shared = !Boolean.getBoolean("own");
        var sshd = SshServer.setUpDefaultServer(); sshd.setPort(0);
        sshd.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(java.nio.file.Files.createTempFile("hk", ".ser")));
        sshd.setPasswordAuthenticator((u, p, s) -> true);
        sshd.setCommandFactory((ch, c) -> new Echo(c));
        sshd.start(); int port = sshd.getPort();
        var jsch = new JSch();
        java.util.function.Supplier<Session> mk = () -> { try { var s = jsch.getSession("u", "127.0.0.1", port); s.setPassword("p"); s.setConfig("StrictHostKeyChecking", "no"); s.connect(10000); return s; } catch (Exception e) { throw new RuntimeException(e); } };
        var one = shared ? mk.get() : null;
        var ok = new LongAdder(); var wrong = new LongAdder(); var errors = new ConcurrentHashMap<String, LongAdder>();
        var pool = Executors.newFixedThreadPool(threads); var done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int id = t;
            pool.execute(() -> {
                Session s = shared ? one : mk.get();
                try {
                    for (int i = 0; i < per; i++) {
                        try {
                            var ch = (ChannelExec) s.openChannel("exec"); var cmd = "c" + id + "_" + i;
                            ch.setCommand(cmd); var in = ch.getInputStream(); ch.connect(10000);
                            var bos = new ByteArrayOutputStream(); in.transferTo(bos); ch.disconnect();
                            if (bos.toString(StandardCharsets.UTF_8).equals("ok:" + cmd)) ok.increment(); else wrong.increment();
                        } catch (Throwable e) { errors.computeIfAbsent(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).split("\n")[0], k -> new LongAdder()).increment(); }
                    }
                } finally { if (!shared) s.disconnect(); done.countDown(); }
            });
        }
        done.await(240, TimeUnit.SECONDS);
        var err = new TreeMap<String, Long>(); errors.forEach((k, v) -> err.put(k, v.sum()));
        System.out.println("RESULT " + (shared ? "one shared session" : "one session per thread") + ", " + threads + " threads x " + per + " exec channels: right " + ok + ", wrong " + wrong + ", errors " + err);
        System.exit(0);
    }
}
