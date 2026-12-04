package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import org.apache.hudi.client.HoodieJavaWriteClient;
import org.apache.hudi.common.model.HoodieAvroPayload;
import org.apache.hudi.config.*;

/**
 * No async-test-lib: writers with a partition each, so no two ever write the same file group. A write that throws
 * is run again with a new client until one returns, as a failed job would be. What does the table hold?
 */
public final class Retry {
    static final int WRITERS = Integer.getInteger("writers", 4);
    static final int COMMITS = Integer.getInteger("commits", 30);

    public static void main(String[] args) throws Exception {
        Consumer<HoodieWriteConfig.Builder> defaults = b -> { };
        Consumer<HoodieWriteConfig.Builder> tight = b -> b
                .withCleanConfig(HoodieCleanConfig.newBuilder().retainCommits(2)
                        .withFailedWritesCleaningPolicy(org.apache.hudi.common.model.HoodieFailedWritesCleaningPolicy.LAZY).build())
                .withArchivalConfig(HoodieArchivalConfig.newBuilder().archiveCommitsWith(4, 5).build());
        for (int run = 0; run < Integer.getInteger("runs", 2); run++) {
            Plain.report("insert-defaults" + run, () -> go(defaults, true));
            Plain.report("upsert-defaults" + run, () -> go(defaults, false));
            Plain.report("insert-retain2" + run, () -> go(tight, true));
            Plain.report("insert-retain2-ignorePostCommit" + run, () -> go(tight.andThen(b -> b.withCanIgnorePostCommitFailures(true)), true));
        }
        Plain.report("oneWriter-insert-retain2", () -> go(tight, true, 1));
        System.exit(0);
    }

    static String go(Consumer<HoodieWriteConfig.Builder> config, boolean insert) throws Exception {
        return go(config, insert, WRITERS);
    }

    static String go(Consumer<HoodieWriteConfig.Builder> config, boolean insert, int writers) throws Exception {
        Lake lake = Lake.create("retry");
        String[] partitions = new String[writers];
        for (int w = 0; w < writers; w++) partitions[w] = "p" + w;
        // one commit first: it creates the metadata table before the writers start
        Set<String> acked = ConcurrentHashMap.newKeySet();
        try (HoodieJavaWriteClient<HoodieAvroPayload> seed = lake.writer(true, config)) {
            List<String> ids = new ArrayList<>();
            for (int w = 0; w < writers; w++) ids.add("p" + w + "/seed");
            Lake.upsert(seed, ids, 0);
            acked.addAll(ids);
        }
        AtomicInteger threw = new AtomicInteger(), threwButCommitted = new AtomicInteger(), gaveUp = new AtomicInteger();
        Map<String, AtomicInteger> reasons = new ConcurrentHashMap<>();
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < writers; i++) {
            int w = i;
            fs.add(pool.submit(() -> {
                HoodieJavaWriteClient<HoodieAvroPayload> client = lake.writer(true, config);
                for (int c = 1; c <= COMMITS; c++) {
                    List<String> ids = List.of("p" + w + "/c" + c + "-a", "p" + w + "/c" + c + "-b");
                    boolean done = false;
                    for (int attempt = 0; attempt < 20 && !done; attempt++) {
                        try {
                            Lake.write(client, ids, c, insert);
                            done = true;
                            acked.addAll(ids);
                        } catch (Throwable e) {
                            threw.incrementAndGet();
                            if (lake.read(partitions).containsKey(ids.get(0))) threwButCommitted.incrementAndGet();
                            reasons.computeIfAbsent(Services.key(e), k -> new AtomicInteger()).incrementAndGet();
                            client.close();
                            client = lake.writer(true, config);
                        }
                    }
                    if (!done) gaveUp.incrementAndGet();
                }
                client.close();
                return null;
            }));
        }
        for (Future<?> f : fs) f.get();
        pool.shutdown();
        Map<String, List<Long>> rows = lake.read(partitions);
        int missing = 0, extraRows = 0, duplicated = 0;
        for (String id : acked) if (!rows.containsKey(id)) missing++;
        for (List<Long> r : rows.values()) {
            if (r.size() > 1) duplicated++;
            extraRows += r.size() - 1;
        }
        return "writes returned for keys=" + acked.size() + " rows in table=" + rows.values().stream().mapToInt(List::size).sum() + " missing keys=" + missing
                + " duplicated keys=" + duplicated + " extra rows=" + extraRows + " writes that threw=" + threw + " of which already in the table=" + threwButCommitted
                + " gave up=" + gaveUp + " " + reasons;
    }
}
