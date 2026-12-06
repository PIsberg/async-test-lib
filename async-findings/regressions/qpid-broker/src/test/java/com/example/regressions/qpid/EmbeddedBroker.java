package com.example.regressions.qpid;

import jakarta.jms.Connection;
import org.apache.qpid.jms.JmsConnectionFactory;
import org.apache.qpid.server.SystemLauncher;

import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * An embedded Apache Qpid Broker-J on a loopback AMQP 1.0 port, with one virtual host on the memory
 * store, and qpid-jms connections to it. The memory store, not Derby: report 87 found the rejected
 * messages lost the same way on both, and a Derby virtual host on a disk more than 90 percent full
 * stops granting producers credit, so {@code send()} would wait forever on such a runner. The
 * broker's files go under {@code target/}, not a JUnit temporary directory, since a broker that failed
 * to stop can keep them open on Windows. The broker has no HTTP management port and makes no outbound
 * connection; the only socket is the loopback AMQP port.
 */
final class EmbeddedBroker implements AutoCloseable {

    private final int port;
    private final SystemLauncher launcher = new SystemLauncher();

    /** @param queues queue definitions, JSON objects with single quotes, comma separated */
    EmbeddedBroker(String queues) throws Exception {
        Path dir = Files.createDirectories(Path.of("target", "qpid", Long.toString(System.nanoTime()))).toAbsolutePath();
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        // The virtual host's initial configuration is a JSON string inside the broker's JSON.
        String vhost = ("{'type':'Memory','queues':[" + queues + "]}").replace('\'', '"').replace("\"", "\\\"");
        String config = """
                {"name":"regression","modelVersion":"9.1",
                 "authenticationproviders":[{"name":"anon","type":"Anonymous"}],
                 "ports":[{"name":"AMQP","bindingAddress":"127.0.0.1","port":"%d","authenticationProvider":"anon",
                           "protocols":["AMQP_1_0"],"virtualhostaliases":[{"name":"default","type":"defaultAlias"},{"name":"nameAlias","type":"nameAlias"}]}],
                 "virtualhostnodes":[{"name":"default","type":"JSON","defaultVirtualHostNode":"true",
                           "virtualHostInitialConfiguration":"%s"}]}
                """.formatted(port, vhost);
        Path initial = dir.resolve("initial.json");
        Files.writeString(initial, config);
        Map<String, Object> attributes = new HashMap<>();
        attributes.put("type", "JSON");
        attributes.put("initialConfigurationLocation", initial.toUri().toURL().toExternalForm());
        attributes.put("storePath", dir.resolve("config.json").toString());
        attributes.put("startupLoggedToSystemOut", false);
        System.setProperty("qpid.work_dir", dir.toString());
        launcher.startup(attributes);
    }

    /** A started connection; {@code options} are qpid-jms URI options, empty for the defaults. */
    Connection connect(String options) throws Exception {
        String uri = "amqp://127.0.0.1:" + port + "?amqp.vhost=default" + (options.isEmpty() ? "" : "&" + options);
        Connection c = new JmsConnectionFactory(uri).createConnection();
        c.start();
        return c;
    }

    @Override
    public void close() {
        launcher.shutdown();
    }
}
