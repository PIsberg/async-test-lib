package com.example;

import com.hivemq.embedded.EmbeddedHiveMQ;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.*;
import java.util.Comparator;

/** HiveMQ Community Edition, embedded, with one TCP listener on loopback and usage statistics off. */
public final class Broker implements AutoCloseable {
    public final int port;
    private final EmbeddedHiveMQ broker;
    private final Path dir;

    public Broker() throws IOException {
        this(0);
    }

    /** @param serverReceiveMaximum the Receive Maximum the broker announces; 0 leaves its default */
    public Broker(int serverReceiveMaximum) throws IOException {
        try (var s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        dir = Files.createTempDirectory("probe-hivemq");
        Path conf = Files.createDirectory(dir.resolve("conf"));
        Files.writeString(conf.resolve("config.xml"), "<hivemq><listeners><tcp-listener><port>" + port
                + "</port><bind-address>127.0.0.1</bind-address></tcp-listener></listeners>"
                + (serverReceiveMaximum == 0 ? "" : "<mqtt><receive-maximum><server-receive-maximum>" + serverReceiveMaximum
                        + "</server-receive-maximum></receive-maximum></mqtt>")
                + "<anonymous-usage-statistics><enabled>false</enabled></anonymous-usage-statistics></hivemq>");
        broker = EmbeddedHiveMQ.builder().withConfigurationFolder(conf)
                .withDataFolder(Files.createDirectory(dir.resolve("data")))
                .withExtensionsFolder(Files.createDirectory(dir.resolve("ext"))).build();
        broker.start().join();
    }

    @Override
    public void close() {
        try {
            broker.stop().join();
            broker.close();
            try (var files = Files.walk(dir)) {
                files.sorted(Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
            }
        } catch (Exception ignored) {
        }
    }
}
