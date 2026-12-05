package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.hudi.client.HoodieJavaWriteClient;
import org.apache.hudi.common.model.HoodieAvroPayload;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import se.deversity.asynctest.AsyncTest;

/** Eight writers, a partition each, multi-writer setup as documented, every other option at its default. */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class HudiProbeTest {
    static final int THREADS = 8;
    static Lake lake;
    static final String[] partitions = new String[THREADS];
    static final Set<String> written = ConcurrentHashMap.newKeySet();
    static final AtomicInteger threw = new AtomicInteger();
    static final AtomicInteger slots = new AtomicInteger();
    static final AtomicLong keys = new AtomicLong();
    static final ThreadLocal<Integer> slot = ThreadLocal.withInitial(() -> slots.getAndIncrement() % THREADS);
    /** one writer per partition, as one job each; guarded by the partition it writes */
    static final ConcurrentHashMap<Integer, Object> turns = new ConcurrentHashMap<>();

    @BeforeAll
    static void start() throws Exception {
        lake = Lake.create("async");
        for (int w = 0; w < THREADS; w++) partitions[w] = "p" + w;
        try (HoodieJavaWriteClient<HoodieAvroPayload> seed = lake.writer(true)) {
            List<String> ids = new ArrayList<>();
            for (String p : partitions) ids.add(p + "/seed");
            Lake.upsert(seed, ids, 0);
            written.addAll(ids);
        }
    }

    /** One job: insert two new rows into this writer's partition, and run it again while it throws. */
    @Order(1)
    @AsyncTest(threads = THREADS, invocations = 20, timeoutMs = 540_000)
    void insertJob() throws Exception {
        int w = slot.get();
        synchronized (turns.computeIfAbsent(w, k -> new Object())) {
            long n = keys.incrementAndGet();
            List<String> ids = List.of("p" + w + "/k" + n + "-a", "p" + w + "/k" + n + "-b");
            for (int attempt = 0; attempt < 20; attempt++) {
                try (HoodieJavaWriteClient<HoodieAvroPayload> client = lake.writer(true)) {
                    Lake.write(client, ids, n, true);
                    written.addAll(ids);
                    return;
                } catch (RuntimeException e) {
                    threw.incrementAndGet();
                }
            }
            throw new IllegalStateException("never written");
        }
    }

    @Order(2)
    @Test
    void everyRowIsThereOnce() throws Exception {
        int rows = lake.read(partitions).values().stream().mapToInt(List::size).sum();
        System.out.println("RESULT insert: keys written=" + written.size() + " rows in table=" + rows + " writes that threw=" + threw + " writer slots=" + slots);
        assertEquals(written.size(), rows);
    }
}
