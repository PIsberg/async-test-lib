package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Eight persistent MQTT 3.1.1 sessions at a time. Each subscriber receives one QoS 1 message and does not acknowledge
 * it, reconnects with clean session off, and then acknowledges everything. One new message is published after the
 * reconnect. Both the unacknowledged message and the new one must arrive: the new one must not take the packet id the
 * unacknowledged one still holds and replace it.
 */
class PacketIdProbeTest {
    static Mq mq;
    static int port;
    static final AtomicInteger ids = new AtomicInteger(), sessions = new AtomicInteger();
    static final Map<String, String> lost = new ConcurrentHashMap<>();

    @BeforeAll
    static void start() throws Exception {
        mq = Mq.start();
        port = Integer.parseInt(mq.url.substring(mq.url.lastIndexOf(':') + 1));
    }

    @AsyncTest(threads = 8, invocations = 3, timeoutMs = 600_000, useVirtualThreads = false)   // Paho's client blocks in synchronized code
    void unacknowledgedPublishSurvivesTheReconnect() throws Exception {
        String id = "raw-" + ids.incrementAndGet();
        RawSub sub = new RawSub(port, id);
        MqttClient pub = mq.client("pub-" + id);
        pub.connect(Mq.options(true));
        try {
            sub.acknowledge = false;
            sub.connect();
            sub.subscribe(id, 1);
            Thread.sleep(500);
            Mq.send(pub, id, "old", 1);
            Collide.await(sub, 1, 10_000);
            assertEquals(1, sub.log.size(), "the first delivery");
            sub.disconnect();
            sub.log.clear();
            sub.acknowledge = true;
            sub.connect();
            Mq.send(pub, id, "new", 1);
            Thread.sleep(15_000);
            sub.disconnect();
            sessions.incrementAndGet();
            boolean old = sub.log.stream().anyMatch(s -> s.startsWith("old#")), fresh = sub.log.stream().anyMatch(s -> s.startsWith("new#"));
            if (!old || !fresh) lost.put(id, String.valueOf(sub.log));
        } finally {
            pub.disconnect();
            pub.close();
        }
    }

    @AfterAll
    static void bothMessagesArrived() {
        mq.close();
        System.out.println("RESULT sessions=" + sessions + " missingAMessage=" + lost.size() + " " + lost);
        assertEquals(0, lost.size(), "sessions that never got the unacknowledged message or the new one");
    }
}
