package com.example.regressions.moquette;

import io.moquette.broker.Server;
import io.moquette.broker.config.MemoryConfig;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Properties;

/** One embedded Moquette broker on a free loopback port, with its default settings bar telemetry, and Paho publishers for it. */
final class Broker implements AutoCloseable {

    private final Server server;
    final int port;

    private Broker(Server server, int port) {
        this.server = server;
        this.port = port;
    }

    static Broker start(Path dataPath) throws IOException {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        Properties p = new Properties();
        p.setProperty("host", "127.0.0.1");
        p.setProperty("port", Integer.toString(port));
        p.setProperty("allow_anonymous", "true");
        p.setProperty("data_path", dataPath.toString().replace('\\', '/') + "/");
        // On by default in 0.17: a thread GETs whatismyip.akamai.com and POSTs the host's public IP,
        // JVM and a persistent id to telemetry.moquette.io. A test has no business phoning home,
        // and CI's egress policy blocks both hosts.
        p.setProperty("telemetry_enabled", "false");
        Server server = new Server();
        server.startServer(new MemoryConfig(p));
        return new Broker(server, port);
    }

    /** A connected publisher with a clean session; {@code publish} returns once the broker has acknowledged. */
    MqttClient publisher(String clientId) throws MqttException {
        MqttClient c = new MqttClient("tcp://127.0.0.1:" + port, clientId, new MemoryPersistence());
        c.setTimeToWait(30_000);
        MqttConnectOptions o = new MqttConnectOptions();
        o.setCleanSession(true);
        o.setConnectionTimeout(30);
        c.connect(o);
        return c;
    }

    static void publish(MqttClient publisher, String topic, String body) throws MqttException {
        publisher.publish(topic, body.getBytes(StandardCharsets.UTF_8), 1, false);
    }

    @Override
    public void close() {
        server.stopServer();
    }
}
