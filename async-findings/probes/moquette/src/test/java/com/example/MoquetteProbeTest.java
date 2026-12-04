package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** Eight sessions at a time against one embedded broker, each with its own topic and clients. */
class MoquetteProbeTest {
    static Mq mq;
    static int port;
    static final AtomicInteger ids = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        mq = Mq.start();
        port = Integer.parseInt(mq.url.substring(mq.url.lastIndexOf(':') + 1));
    }

    @AfterAll
    static void stop() throws Exception {
        mq.close();
    }

    /** Control: a connected subscriber. */
    @AsyncTest(threads = 8, invocations = 5, timeoutMs = 600_000)
    void connectedSubscriberGetsEveryPublish() throws Exception {
        assertEquals(20, publishTo("on", false, 20));
    }

    @AsyncTest(threads = 8, invocations = 5, timeoutMs = 600_000)
    void awayPersistentSubscriberGetsEveryPublish() throws Exception {
        assertEquals(50, publishTo("away", true, 50));
    }

    @AsyncTest(threads = 8, invocations = 3, timeoutMs = 600_000)
    void unacknowledgedPublishIsRedeliveredAfterReconnect() throws Exception {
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
            assertTrue(sub.log.stream().anyMatch(s -> s.startsWith("old#")), "the unacknowledged publish is lost, got " + sub.log);
        } finally {
            pub.disconnect();
            pub.close();
        }
    }

    private static int publishTo(String kind, boolean away, int count) throws Exception {
        String id = kind + "-" + ids.incrementAndGet();
        Plain.Seen seen = new Plain.Seen();
        MqttClient sub = mq.client("sub-" + id);
        MqttClient pub = mq.client("pub-" + id);
        sub.setCallback(seen);
        try {
            sub.connect(Mq.options(false));
            sub.subscribe(id, 1);
            if (away) sub.disconnect();
            pub.connect(Mq.options(true));
            Set<String> acked = new HashSet<>();
            for (int i = 0; i < count; i++) {
                Mq.send(pub, id, "m" + i, 1);
                acked.add("m" + i);
                // a connected subscriber must not be outrun: this control is about delivery, not queueing
                if (!away) Thread.sleep(10);
            }
            if (away) sub.connect(Mq.options(false));
            Plain.settle(seen, acked);
            sub.disconnect();
            pub.disconnect();
            return seen.count.size();
        } finally {
            if (sub.isConnected()) sub.disconnectForcibly(0, 0);
            if (pub.isConnected()) pub.disconnectForcibly(0, 0);
            sub.close();
            pub.close();
        }
    }
}
