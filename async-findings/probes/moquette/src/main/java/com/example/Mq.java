package com.example;

import io.moquette.broker.Server;
import io.moquette.broker.config.MemoryConfig;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Properties;
import org.eclipse.paho.client.mqttv3.*;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;

/** One embedded Moquette broker on a loopback port, and Paho clients for it. */
public final class Mq implements AutoCloseable {
    private final Server server;
    final String url;

    private Mq(Server server, int port) {
        this.server = server;
        this.url = "tcp://127.0.0.1:" + port;
    }

    public static Mq start() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        Properties p = new Properties();
        p.setProperty("host", "127.0.0.1");
        p.setProperty("port", Integer.toString(port));
        p.setProperty("allow_anonymous", "true");
        p.setProperty("data_path", Files.createTempDirectory("moquette").toString().replace('\\', '/') + "/");
        p.setProperty("telemetry_enabled", "false");
        // -Dmq.set=key=value,key=value overrides broker settings; nothing set means the broker's defaults.
        for (String pair : System.getProperty("mq.set", "").split(",")) {
            if (!pair.isBlank()) {
                p.setProperty(pair.substring(0, pair.indexOf('=')), pair.substring(pair.indexOf('=') + 1));
            }
        }
        Server server = new Server();
        server.startServer(new MemoryConfig(p));
        return new Mq(server, port);
    }

    public MqttClient client(String id) throws MqttException {
        MqttClient c = new MqttClient(url, id, new MemoryPersistence());
        c.setTimeToWait(30_000);
        return c;
    }

    public static MqttConnectOptions options(boolean clean) {
        MqttConnectOptions o = new MqttConnectOptions();
        o.setCleanSession(clean);
        o.setMaxInflight(1000);
        o.setConnectionTimeout(30);
        return o;
    }

    public static void send(MqttClient c, String topic, String body, int qos) throws MqttException {
        c.publish(topic, body.getBytes(StandardCharsets.UTF_8), qos, false);
    }

    @Override
    public void close() {
        server.stopServer();
    }
}
