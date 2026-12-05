package com.example;

import jakarta.jms.Connection;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.apache.qpid.jms.JmsConnectionFactory;
import org.apache.qpid.server.SystemLauncher;

/**
 * An embedded Apache Qpid Broker-J on a loopback AMQP 1.0 port, and JMS connections to it.
 * -Dstore=Derby keeps the virtual host in a Derby message store; the default is the memory store.
 */
public final class Broker implements AutoCloseable {
    static final String STORE = System.getProperty("store", "Memory");

    public final Path dir;
    public final int port;
    private SystemLauncher launcher;

    private final String queues;

    /** @param queues queue definitions, JSON objects with single quotes, comma separated */
    public Broker(String queues) throws Exception {
        this.queues = queues;
        this.dir = Files.createTempDirectory("qpid");
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        start();
    }

    public void start() throws Exception {
        // Queues are given as JSON with single quotes; the broker wants the virtual host as a string inside JSON.
        String vhost = ("{'type':'" + (STORE.equals("Memory") ? "Memory" : "DERBY") + "'"
                + (STORE.equals("Memory") ? "" : ",'storePath':'" + dir.resolve("messages").toString().replace('\\', '/') + "'")
                + ",'queues':[" + queues + "]}").replace('\'', '"').replace("\"", "\\\"");
        String config = """
                {"name":"probe","modelVersion":"9.1",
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
        launcher = new SystemLauncher();
        launcher.startup(attributes);
    }

    public void stop() {
        launcher.shutdown();
    }

    public Connection connect() throws Exception {
        return connect("");
    }

    public Connection connect(String options) throws Exception {
        var factory = new JmsConnectionFactory("amqp://127.0.0.1:" + port + "?amqp.vhost=default" + (options.isEmpty() ? "" : "&" + options));
        Connection c = factory.createConnection();
        c.start();
        return c;
    }

    @Override
    public void close() {
        stop();
    }
}
