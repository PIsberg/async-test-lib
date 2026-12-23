package com.example.regressions.moquette;

// caught-by #1911: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.moquette.Runs.causeChain;
import static com.example.regressions.moquette.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Moquette broker 0.17 (the latest on Maven Central; the report found the same on 0.18.2, which is
 * only a GitHub release): a QoS 1 publish that a persistent subscriber read but did not acknowledge
 * before its connection dropped is lost when the broker sends a new publish after the reconnect
 * (async-findings report 77, finding 2, #1911). The broker had already acknowledged it to the
 * publisher. Each {@code MQTTConnection} starts its packet id counter at 0, the unacknowledged
 * publish is resent only by the 5 s {@code InflightResender}, so the first new publish takes
 * packet id 1 again, and {@code Session.sendPublishQos1} puts it in the in-flight window over the
 * old one and releases that, logging nothing.
 *
 * <p>The invariant is MQTT 3.1.1 section 4.4: when a client with clean session off reconnects,
 * the server resends every QoS 1 publish it has not had acknowledged. Four workers per round, each
 * with its own topic, publisher and bare-socket subscriber: the subscriber reads publish "old"
 * without acknowledging it, disconnects and reconnects, then publish "new" follows. After
 * reconnecting the subscriber must read "old" again. On 0.17 the report lost one unacknowledged
 * publish for every new one sent after the reconnect (1 of 1, 3 of 8, 8 of 8), also after staying
 * away 6 s first. The twin is the same with the publisher waiting for the redelivery of "old"
 * before it sends "new", so no new publish can take its packet id.
 */
class ReconnectPacketIdTest {

    private static final int THREADS = 4;
    /** Twice the broker's 5 s resend period: a broker that still holds "old" has resent it by then. */
    private static final long REDELIVERY_MILLIS = 12_000;

    private static Broker broker;

    @BeforeAll
    static void start() throws Exception {
        // under target/, not a @TempDir: the stopped broker keeps its checkpoint file open on Windows
        broker = Broker.start(Files.createTempDirectory(Files.createDirectories(Path.of("target", "moquette-data")), "broker"));
    }

    @AfterAll
    static void stop() {
        broker.close();
    }

    private static void run(boolean waitForRedelivery, int rounds) throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        Usefulness.run(config(THREADS, rounds).build(), () -> {
            String id = "s" + bodies.getAndIncrement() + "-" + (waitForRedelivery ? "twin" : "bug");
            RawSubscriber sub = new RawSubscriber(broker.port, id);
            MqttClient pub = broker.publisher("pub-" + id);
            try {
                sub.acknowledge = false;
                sub.connectAndSubscribe(id);
                Broker.publish(pub, id, "old"); // returns once the broker has acknowledged it
                if (!sub.awaitPayload("old", 30_000)) {
                    throw new IllegalStateException(id + " never read the first delivery of old: " + sub.log);
                }
                sub.disconnect();
                sub.log.clear();
                sub.acknowledge = true;
                sub.connect();
                if (waitForRedelivery) {
                    sub.awaitPayload("old", 3 * REDELIVERY_MILLIS);
                    Broker.publish(pub, id, "new");
                    sub.awaitPayload("new", 30_000);
                } else {
                    Broker.publish(pub, id, "new");
                    sub.awaitPayload("new", 30_000);
                    sub.awaitPayload("old", REDELIVERY_MILLIS);
                }
                if (!sub.seen("old") || !sub.seen("new")) {
                    throw new AssertionError("publish old to " + id + ", acknowledged to its publisher,"
                            + " was not redelivered after the reconnect; the subscriber read only " + sub.log);
                }
            } finally {
                try {
                    sub.disconnect();
                } finally {
                    try {
                        pub.disconnect();
                    } finally {
                        pub.close();
                    }
                }
            }
        });
    }

    @Test
    @Tag("async-finding-1911")
    void aPublishAfterAReconnectReusesThePacketIdOfAnUnacknowledgedOneAndReplacesIt() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false, 3));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("was not redelivered after the reconnect; the subscriber read only [new#1]"), chain);
    }

    @Test
    void waitingForTheRedeliveryBeforeTheNextPublishLosesNothing() throws Throwable {
        run(true, 3);
    }
}
