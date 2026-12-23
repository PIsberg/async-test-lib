package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * A broker configured to keep 1,000 messages per session (session_message_queue_size=1000). Eight persistent
 * subscribers at a time go away; a publisher sends each of them 50 QoS 1 messages, every one acknowledged with
 * PUBACK; the subscriber comes back. Every acknowledged message must reach it.
 */
class SessionQueueProbeTest {
    static final int MESSAGES = 50;
    static Mq mq;
    static final AtomicInteger ids = new AtomicInteger(), subscribers = new AtomicInteger();
    static final Map<String, Integer> short_ = new ConcurrentHashMap<>();

    @BeforeAll
    static void start() throws Exception {
        System.setProperty("mq.set", "session_message_queue_size=1000");
        mq = Mq.start();
    }

    @AsyncTest(threads = 8, invocations = 5, timeoutMs = 600_000, useVirtualThreads = false)   // Paho's client blocks in synchronized code
    void awaySubscriberGetsEveryAcknowledgedPublish() throws Exception {
        String id = "away-" + ids.incrementAndGet();
        Plain.Seen seen = new Plain.Seen();
        MqttClient sub = mq.client("sub-" + id);
        MqttClient pub = mq.client("pub-" + id);
        sub.setCallback(seen);
        try {
            sub.connect(Mq.options(false));
            sub.subscribe(id, 1);
            sub.disconnect();
            pub.connect(Mq.options(true));
            Set<String> acked = new HashSet<>();
            for (int i = 0; i < MESSAGES; i++) {
                Mq.send(pub, id, "m" + i, 1);          // returns once the broker's PUBACK arrived
                acked.add("m" + i);
            }
            sub.connect(Mq.options(false));
            Plain.settle(seen, acked);
            subscribers.incrementAndGet();
            if (seen.count.size() != MESSAGES) short_.put(id, seen.count.size());
        } finally {
            if (sub.isConnected()) sub.disconnectForcibly(1000, 1000);
            if (pub.isConnected()) pub.disconnectForcibly(1000, 1000);
            sub.close();
            pub.close();
        }
    }

    @AfterAll
    static void everyAcknowledgedPublishArrived() {
        mq.close();
        int lost = short_.values().stream().mapToInt(n -> MESSAGES - n).sum();
        System.out.println("RESULT subscribers=" + subscribers + " short=" + short_.size() + " acknowledgedButLost=" + lost
                + " of " + subscribers.get() * MESSAGES);
        assertEquals(0, lost, "acknowledged QoS 1 messages that never reached the persistent subscriber");
    }
}
