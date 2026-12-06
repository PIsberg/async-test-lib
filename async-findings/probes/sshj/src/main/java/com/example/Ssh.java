package com.example;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.transport.verification.PromiscuousVerifier;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.common.session.Session;
import org.apache.sshd.common.session.SessionListener;
import org.apache.sshd.core.CoreModuleProperties;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;

/** An Apache MINA SSHD server with SFTP on loopback, and sshj clients for it. */
public final class Ssh implements AutoCloseable {
    public final SshServer server = SshServer.setUpDefaultServer();
    public final Path root;
    public final LongAdder keyExchanges = new LongAdder();

    /** @param rekeyBytes the server asks for new keys after this many bytes, 0 for its default */
    public Ssh(long rekeyBytes) throws IOException {
        root = Files.createTempDirectory("sshj-probe");
        server.setHost("127.0.0.1");
        server.setPort(0);
        server.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(root.resolve("hostkey.ser")));
        server.setPasswordAuthenticator((user, password, session) -> true);
        server.setSubsystemFactories(List.of(new SftpSubsystemFactory()));
        server.setFileSystemFactory(new VirtualFileSystemFactory(root));
        if (rekeyBytes > 0) CoreModuleProperties.REKEY_BYTES_LIMIT.set(server, rekeyBytes);
        server.addSessionListener(new SessionListener() {
            @Override
            public void sessionEvent(Session session, Event event) {
                if (event == Event.KeyEstablished) keyExchanges.increment();
            }
        });
        server.start();
    }

    public SSHClient client() throws IOException {
        var ssh = new SSHClient();
        ssh.addHostKeyVerifier(new PromiscuousVerifier());
        ssh.connect("127.0.0.1", server.getPort());
        ssh.authPassword("user", "password");
        return ssh;
    }

    @Override
    public void close() throws IOException {
        server.stop(true);
    }
}
