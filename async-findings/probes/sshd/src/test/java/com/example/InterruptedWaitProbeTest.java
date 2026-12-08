package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.EnumSet;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ClientChannel;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.future.DefaultAuthFuture;
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Two threads per round. One waits in an uninterruptible SSHD wait (ClientChannel.waitFor on a channel whose command
 * never exits, or SshFuture.awaitUninterruptibly on a future nobody completes), 1.5 s at most. The other interrupts
 * it after 300 ms, as an executor shutdown would. The wait may run on to its timeout, but the waiting thread must
 * find its interrupt flag set when it returns.
 */
class InterruptedWaitProbeTest {
    static SshServer server;
    static SshClient client;
    static ClientSession session;
    static final AtomicInteger slots = new AtomicInteger();
    static final AtomicReference<Thread> waiter = new AtomicReference<>();
    static final Map<String, AtomicInteger> outcomes = new ConcurrentHashMap<>();

    /** A command that never exits, so the channel stays open. */
    static final class Silent implements Command {
        public void setInputStream(InputStream in) { }
        public void setOutputStream(OutputStream o) { }
        public void setErrorStream(OutputStream e) { }
        public void setExitCallback(ExitCallback c) { }
        public void start(ChannelSession channel, Environment env) { }
        public void destroy(ChannelSession channel) { }
    }

    @BeforeAll
    static void connect() throws Exception {
        server = SshServer.setUpDefaultServer();
        server.setHost("127.0.0.1");
        server.setPort(0);
        server.setKeyPairProvider(new SimpleGeneratorHostKeyProvider());
        server.setPasswordAuthenticator((u, p, s) -> true);
        server.setCommandFactory((c, line) -> new Silent());
        server.start();
        client = SshClient.setUpDefaultClient();
        client.setServerKeyVerifier(AcceptAllServerKeyVerifier.INSTANCE);
        client.start();
        session = client.connect("u", "127.0.0.1", server.getPort()).verify(20_000).getSession();
        session.addPasswordIdentity("p");
        session.auth().verify(20_000);
    }

    @AsyncTest(threads = 2, invocations = 8, timeoutMs = 120_000, useVirtualThreads = false)
    void interruptAThreadWaitingForAChannel() throws Exception {
        if (slots.getAndIncrement() % 2 == 0) {
            try (ClientChannel channel = session.createExecChannel("silent")) {
                channel.open().verify(20_000);
                waiter.set(Thread.currentThread());
                channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 1_500);
                record("ClientChannel.waitFor", Thread.interrupted());
            }
        } else {
            interruptTheWaiter();
        }
    }

    @AsyncTest(threads = 2, invocations = 8, timeoutMs = 120_000, useVirtualThreads = false)
    void interruptAThreadAwaitingAFuture() throws Exception {
        if (slots.getAndIncrement() % 2 == 0) {
            DefaultAuthFuture never = new DefaultAuthFuture("never", null);
            waiter.set(Thread.currentThread());
            never.awaitUninterruptibly(1_500);
            record("SshFuture.awaitUninterruptibly", Thread.interrupted());
        } else {
            interruptTheWaiter();
        }
    }

    static void interruptTheWaiter() throws InterruptedException {
        Thread w;
        while ((w = waiter.get()) == null) {
            Thread.onSpinWait();
        }
        Thread.sleep(300);
        waiter.set(null);
        w.interrupt();
    }

    static void record(String call, boolean flag) {
        outcomes.computeIfAbsent(call + ": interrupt flag " + flag, k -> new AtomicInteger()).incrementAndGet();
    }

    @AfterAll
    static void everyInterruptedWaiterKeptItsFlag() throws Exception {
        session.close();
        client.stop();
        server.stop(true);
        int lost = outcomes.entrySet().stream().filter(e -> e.getKey().endsWith("false")).mapToInt(e -> e.getValue().get()).sum();
        System.out.println("RESULT " + new java.util.TreeMap<>(outcomes));
        assertEquals(0, lost, "interrupted waits that returned with the interrupt flag cleared");
    }
}
