package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.serialization.*;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.kafka.test.EmbeddedKafkaKraftBroker;
import se.deversity.asynctest.AsyncTest;

/** Six callers per round share one idempotent KafkaProducer and send to one topic. */
class SharedProducerProbeTest {
    static EmbeddedKafkaKraftBroker broker;
    static KafkaProducer<String, String> producer;
    static final Set<String> acked = ConcurrentHashMap.newKeySet();
    static final String TOPIC = "probe-topic";

    @BeforeAll
    static void open() {
        broker = new EmbeddedKafkaKraftBroker(1, 1, TOPIC);
        broker.afterPropertiesSet();
        Properties p = new Properties();
        p.put("bootstrap.servers", broker.getBrokersAsString());
        p.put("key.serializer", StringSerializer.class.getName());
        p.put("value.serializer", StringSerializer.class.getName());
        p.put("enable.idempotence", "true");
        p.put("acks", "all");
        producer = new KafkaProducer<>(p);
    }

    @AfterAll
    static void close() {
        producer.close();
        broker.destroy();
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 60_000)
    void sixCallersShareOneProducer() throws Exception {
        String id = Thread.currentThread().getId() + "-" + System.nanoTime();
        producer.send(new ProducerRecord<>(TOPIC, "k", id)).get(10, TimeUnit.SECONDS);
        acked.add(id);
    }

    @AfterAll
    static void everyAckedIdWasDeliveredExactlyOnce() {
        Properties cprops = new Properties();
        cprops.put("bootstrap.servers", broker.getBrokersAsString());
        cprops.put("key.deserializer", StringDeserializer.class.getName());
        cprops.put("value.deserializer", StringDeserializer.class.getName());
        cprops.put("group.id", "verify-group");
        cprops.put("auto.offset.reset", "earliest");
        Map<String, Integer> counts = new HashMap<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(cprops)) {
            consumer.subscribe(List.of(TOPIC));
            long deadline = System.currentTimeMillis() + 20000;
            while (System.currentTimeMillis() < deadline && counts.values().stream().mapToInt(Integer::intValue).sum() < acked.size()) {
                ConsumerRecords<String, String> recs = consumer.poll(Duration.ofMillis(500));
                for (var r : recs) counts.merge(r.value(), 1, Integer::sum);
            }
        }
        for (String id : acked) {
            assertEquals(1, counts.getOrDefault(id, 0), "delivery count for " + id);
        }
    }
}
