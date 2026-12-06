package com.example;

import com.jcraft.jsch.*;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** Eight workers open exec channels on one shared JSch session against an embedded SSHD that echoes the command. */
class ExecTest {
    static SshServer sshd; static Session session;
    static final AtomicInteger seq = new AtomicInteger();
    static final AtomicLong ok = new AtomicLong(), wrong = new AtomicLong(), failed = new AtomicLong();

    @BeforeAll
    static void start() throws Exception {
        sshd = SshServer.setUpDefaultServer(); sshd.setPort(0);
        sshd.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(java.nio.file.Files.createTempFile("hkt", ".ser")));
        sshd.setPasswordAuthenticator((u, p, s) -> true);
        sshd.setCommandFactory((ch, c) -> new Exec.Echo(c));
        sshd.start();
        session = new JSch().getSession("u", "127.0.0.1", sshd.getPort()); session.setPassword("p"); session.setConfig("StrictHostKeyChecking", "no"); session.connect(10000);
    }

    @AsyncTest(threads = 8, invocations = 200, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void exec() {
        try {
            var ch = (ChannelExec) session.openChannel("exec"); var cmd = "c" + seq.getAndIncrement();
            ch.setCommand(cmd); var in = ch.getInputStream(); ch.connect(10000);
            var bos = new ByteArrayOutputStream(); in.transferTo(bos); ch.disconnect();
            if (bos.toString(StandardCharsets.UTF_8).equals("ok:" + cmd)) ok.incrementAndGet(); else wrong.incrementAndGet();
        } catch (Exception e) { failed.incrementAndGet(); }
    }

    @AfterAll
    static void report() throws Exception { session.disconnect(); sshd.stop(); System.out.println("RESULT right=" + ok + " wrong=" + wrong + " failed=" + failed); }
}
