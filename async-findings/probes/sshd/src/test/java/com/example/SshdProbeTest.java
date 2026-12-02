package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.OutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * One embedded server and one shared client: a wrong password is refused, every command runs as the
 * user that authenticated, and exec channels sharing one session each get their own output.
 */
class SshdProbeTest {
    static final SshServer SERVER = SshServer.setUpDefaultServer();
    static final SshClient CLIENT = SshClient.setUpDefaultClient();
    static ClientSession SHARED;

    @BeforeAll
    static void startServer() {
        try {
            SERVER.setHost("127.0.0.1");
            SERVER.setPort(0);
            SERVER.setKeyPairProvider(new SimpleGeneratorHostKeyProvider());
            SERVER.setPasswordAuthenticator((user, password, session) -> password.equals("pw-" + user));
            SERVER.setCommandFactory((channel, command) -> new Echo(command));
            SERVER.start();
            CLIENT.setServerKeyVerifier(AcceptAllServerKeyVerifier.INSTANCE);
            CLIENT.start();
            SHARED = login("shared", "pw-shared");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Writes the authenticated user and the command it was given. */
    static final class Echo implements Command {
        final String command;
        OutputStream out;
        ExitCallback exit;

        Echo(String command) {
            this.command = command;
        }

        @Override public void setInputStream(InputStream in) { }
        @Override public void setOutputStream(OutputStream o) { out = o; }
        @Override public void setErrorStream(OutputStream e) { }
        @Override public void setExitCallback(ExitCallback c) { exit = c; }

        @Override
        public void start(ChannelSession channel, Environment env) throws java.io.IOException {
            String user = channel.getSession().getUsername();
            out.write((user + ":" + command).getBytes(StandardCharsets.UTF_8));
            out.flush();
            exit.onExit(0);
        }

        @Override public void destroy(ChannelSession channel) { }
    }

    static ClientSession login(String user, String password) throws Exception {
        ClientSession s = CLIENT.connect(user, "127.0.0.1", SERVER.getPort()).verify(20_000).getSession();
        try {
            s.addPasswordIdentity(password);
            s.auth().verify(20_000);
            return s;
        } catch (Exception e) {
            s.close();
            throw e;
        }
    }

    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger admitted = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " wrong=" + wrong + " admitted=" + admitted + " errors=" + errors);
        assertEquals(0, errors.get(), "an SSH call threw");
        assertEquals(0, wrong.get(), "a command returned another user's or another command's output");
        assertEquals(0, admitted.get(), "a wrong password authenticated");
    }

    @AfterAll
    static void stop() throws Exception {
        SHARED.close();
        CLIENT.stop();
        SERVER.stop(true);
    }

    @AsyncTest(threads = 6, invocations = 20, detectAll = true, timeoutMs = 600_000)
    void body() {
        int n = bodies.incrementAndGet();
        String user = "u" + n;
        try {
            try (ClientSession s = login(user, "pw-" + user)) {
                if (!(user + ":own-" + n).equals(s.executeRemoteCommand("own-" + n))) wrong.incrementAndGet();
            }
            if (!("shared:multi-" + n).equals(SHARED.executeRemoteCommand("multi-" + n))) wrong.incrementAndGet();
            try (ClientSession bad = login(user, "pw-u" + (n + 1))) {
                admitted.incrementAndGet();
            } catch (org.apache.sshd.common.SshException refused) {
                // refused, as it must be
            }
        } catch (Throwable e) {
            if (errors.incrementAndGet() < 4) e.printStackTrace(System.out);
        }
    }
}
