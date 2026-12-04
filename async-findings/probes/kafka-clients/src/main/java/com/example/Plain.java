package com.example;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.serialization.*;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.EmbeddedKafkaKraftBroker;

/**
 * One shared KafkaProducer (idempotence enabled) is raced by N threads sending to one topic;
 * every send is read back by a consumer exactly once, with no gaps and no duplicates, and each
 * thread's own messages keep their sent order within the partition they land on.
 */
public final class Plain {
    public static void main(String[] args) throws Exception {
        int producers = Integer.parseInt(args[0]), perProducer = Integer.parseInt(args[1]);
        int total = producers * perProducer;
        String topic = "probe-topic";

        EmbeddedKafkaBroker broker = new EmbeddedKafkaKraftBroker(1, 1, topic);
        broker.afterPropertiesSet();
        try {
            String bootstrap = broker.getBrokersAsString();

            Properties pprops = new Properties();
            pprops.put("bootstrap.servers", bootstrap);
            pprops.put("key.serializer", StringSerializer.class.getName());
            pprops.put("value.serializer", StringSerializer.class.getName());
            pprops.put("enable.idempotence", "true");
            pprops.put("acks", "all");
            pprops.put("retries", "3");

            Set<String> sentIds = ConcurrentHashMap.newKeySet();
            AtomicInteger sendErrors = new AtomicInteger();

            try (KafkaProducer<String, String> producer = new KafkaProducer<>(pprops)) {
                ExecutorService pool = Executors.newFixedThreadPool(producers);
                CyclicBarrier gate = new CyclicBarrier(producers);
                List<Future<?>> fs = new ArrayList<>();
                for (int p = 0; p < producers; p++) {
                    final int pid = p;
                    fs.add(pool.submit(() -> {
                        try {
                            gate.await();
                            List<Future<RecordMetadata>> acks = new ArrayList<>();
                            for (int i = 0; i < perProducer; i++) {
                                String id = pid + "-" + i;
                                acks.add(producer.send(new ProducerRecord<>(topic, "k" + pid, id)));
                            }
                            for (int i = 0; i < acks.size(); i++) {
                                try {
                                    acks.get(i).get(30, TimeUnit.SECONDS);
                                    sentIds.add(pid + "-" + i);
                                } catch (Exception e) {
                                    sendErrors.incrementAndGet();
                                }
                            }
                        } catch (Exception ignored) {
                        }
                    }));
                }
                for (var f : fs) f.get(60, TimeUnit.SECONDS);
                pool.shutdown();
            }

            Properties cprops = new Properties();
            cprops.put("bootstrap.servers", bootstrap);
            cprops.put("key.deserializer", StringDeserializer.class.getName());
            cprops.put("value.deserializer", StringDeserializer.class.getName());
            cprops.put("group.id", "probe-group");
            cprops.put("auto.offset.reset", "earliest");

            Map<String, List<String>> byKeyInOrder = new ConcurrentHashMap<>();
            Map<String, Integer> receivedCounts = new HashMap<>();
            try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(cprops)) {
                consumer.subscribe(List.of(topic));
                long deadline = System.currentTimeMillis() + 20000;
                while (System.currentTimeMillis() < deadline && receivedCounts.values().stream().mapToInt(Integer::intValue).sum() < sentIds.size()) {
                    ConsumerRecords<String, String> recs = consumer.poll(Duration.ofMillis(500));
                    for (var r : recs) {
                        receivedCounts.merge(r.value(), 1, Integer::sum);
                        byKeyInOrder.computeIfAbsent(r.key(), k -> new ArrayList<>()).add(r.value());
                    }
                }
            }

            int missing = 0, duplicated = 0;
            for (String id : sentIds) {
                int c = receivedCounts.getOrDefault(id, 0);
                if (c == 0) missing++;
                else if (c > 1) duplicated++;
            }
            int outOfOrder = 0;
            for (var e : byKeyInOrder.entrySet()) {
                List<String> seq = e.getValue();
                for (int i = 1; i < seq.size(); i++) {
                    int a = Integer.parseInt(seq.get(i - 1).split("-")[1]);
                    int b = Integer.parseInt(seq.get(i).split("-")[1]);
                    if (b < a) outOfOrder++;
                }
            }

            System.out.println("RESULT producers=" + producers + " perProducer=" + perProducer
                    + " acked=" + sentIds.size() + " sendErrors=" + sendErrors.get()
                    + " missingAfterConsume=" + missing + " duplicated=" + duplicated
                    + " outOfOrderWithinKey=" + outOfOrder);
        } finally {
            broker.destroy();
        }
    }
}
