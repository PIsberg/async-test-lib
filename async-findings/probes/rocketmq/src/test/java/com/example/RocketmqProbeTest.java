package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import se.deversity.asynctest.AsyncTest;

/** Eight threads writing keyed messages to a compacted topic of one broker in this JVM, compaction every second. */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RocketmqProbeTest {
    static final String TOPIC = "compacted";
    static Mq mq;
    static DefaultMQProducer producer;
    static final Map<String, Long> acked = new ConcurrentHashMap<>();
    static final AtomicLong sends = new AtomicLong();
    static final AtomicInteger writers = new AtomicInteger();
    static final ThreadLocal<Integer> writer = new ThreadLocal<>();

    @BeforeAll
    static void start() throws Exception {
        System.setProperty("compactEvery", "1000");
        mq = Mq.start();
        mq.topic(TOPIC, 2, Map.of("+cleanup.policy", "COMPACTION"));
        producer = mq.producer("probe");
    }

    @AfterAll
    static void stop() {
        producer.shutdown();
        mq.close();
    }

    /** One long invocation per thread, so that each writer keeps its own keys and its versions only rise. */
    @Order(1)
    @AsyncTest(threads = 8, invocations = 1, timeoutMs = 600_000)
    void write() {
        int t = writers.getAndIncrement();
        AtomicBoolean stop = new AtomicBoolean();
        long end = System.currentTimeMillis() + 1_000L * Integer.getInteger("seconds", 200);
        Thread timer = new Thread(() -> {
            Plain.pause(end - System.currentTimeMillis());
            stop.set(true);
        });
        timer.start();
        Compact.write(producer, TOPIC, t, acked, sends, stop);
    }

    @Order(2)
    @Test
    void theNewestValueOfEveryKeyIsStillThere() throws Exception {
        Plain.pause(12_000);
        String result = Compact.read(mq.namesrv, TOPIC, acked, "probe");
        System.out.println("RESULT acknowledged sends=" + sends + " " + result);
        assertEquals("missing=0 older than acknowledged=0", result.substring(result.indexOf("missing=")));
    }
}
