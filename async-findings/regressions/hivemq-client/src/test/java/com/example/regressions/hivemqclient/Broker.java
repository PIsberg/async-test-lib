package com.example.regressions.hivemqclient;

import com.hivemq.embedded.EmbeddedHiveMQ;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

/** HiveMQ Community Edition, embedded, with one TCP listener on loopback and usage statistics off. */
final class Broker implements AutoCloseable {
    final int port;
    private final EmbeddedHiveMQ broker;
    private final Path dir;

    Broker() throws IOException {
        try (ServerSocket free = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            port = free.getLocalPort();
        }
        dir = Files.createTempDirectory("findings-hivemq");
        Path conf = Files.createDirectory(dir.resolve("conf"));
        Files.writeString(conf.resolve("config.xml"), "<hivemq><listeners><tcp-listener><port>" + port
                + "</port><bind-address>127.0.0.1</bind-address></tcp-listener></listeners>"
                + "<anonymous-usage-statistics><enabled>false</enabled></anonymous-usage-statistics></hivemq>");
        broker = EmbeddedHiveMQ.builder().withConfigurationFolder(conf)
                .withDataFolder(Files.createDirectory(dir.resolve("data")))
                .withExtensionsFolder(Files.createDirectory(dir.resolve("ext"))).build();
        broker.start().join();
    }

    @Override
    public void close() throws Exception {
        broker.stop().join();
        broker.close();
        List<Path> files;
        try (var walk = Files.walk(dir)) {
            files = walk.sorted(Comparator.reverseOrder()).toList();
        }
        for (Path file : files) {
            file.toFile().delete(); // what the broker still holds open on Windows stays in the temp directory
        }
    }
}
