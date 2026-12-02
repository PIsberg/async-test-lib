import java.io.OutputStream;
import java.io.InputStream;
import java.util.EnumSet;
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

/**
 * Agent-free, library-free repro (Apache SSHD only). A thread waiting in ClientChannel.waitFor, or
 * in SshFuture.awaitUninterruptibly, is interrupted; afterwards its interrupt flag is clear and no
 * exception told it.
 * Run: java -cp sshd-core;sshd-common;slf4j-api;slf4j-nop LostInterrupt.java
 */
public class LostInterrupt {
    /** A command that never exits, so the channel stays open. */
    static final class Silent implements Command {
        public void setInputStream(InputStream in) { }
        public void setOutputStream(OutputStream o) { }
        public void setErrorStream(OutputStream e) { }
        public void setExitCallback(ExitCallback c) { }
        public void start(ChannelSession channel, Environment env) { }
        public void destroy(ChannelSession channel) { }
    }

    public static void main(String[] args) throws Exception {
        SshServer server = SshServer.setUpDefaultServer();
        server.setHost("127.0.0.1");
        server.setPort(0);
        server.setKeyPairProvider(new SimpleGeneratorHostKeyProvider());
        server.setPasswordAuthenticator((u, p, s) -> true);
        server.setCommandFactory((c, line) -> new Silent());
        server.start();
        try (SshClient client = SshClient.setUpDefaultClient()) {
            client.setServerKeyVerifier(AcceptAllServerKeyVerifier.INSTANCE);
            client.start();
            try (ClientSession session = client.connect("u", "127.0.0.1", server.getPort()).verify(20_000).getSession()) {
                session.addPasswordIdentity("p");
                session.auth().verify(20_000);
                try (ClientChannel channel = session.createExecChannel("silent")) {
                    channel.open().verify(20_000);
                    run("ClientChannel.waitFor(CLOSED, 3000 ms)", () ->
                            "returned " + channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 3_000));
                }
            }
        } finally {
            server.stop(true);
        }
        DefaultAuthFuture future = new DefaultAuthFuture("never", null);
        run("SshFuture.awaitUninterruptibly(3000 ms)", () -> "returned " + future.awaitUninterruptibly(3_000));
    }

    interface Wait {
        String run() throws Exception;
    }

    static void run(String name, Wait wait) throws Exception {
        String[] out = new String[1];
        Thread t = new Thread(() -> {
            long t0 = System.nanoTime();
            String r;
            try {
                r = wait.run();
            } catch (Exception e) {
                r = "threw " + e.getClass().getSimpleName();
            }
            out[0] = r + " after " + (System.nanoTime() - t0) / 1_000_000 + " ms, interrupt flag " + Thread.currentThread().isInterrupted();
        });
        t.start();
        Thread.sleep(500);
        t.interrupt();
        t.join();
        System.out.println(name + " interrupted at 500 ms: " + out[0]);
    }
}
