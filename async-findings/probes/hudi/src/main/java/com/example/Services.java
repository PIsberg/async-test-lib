package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import org.apache.hudi.client.HoodieJavaWriteClient;
import org.apache.hudi.client.WriteStatus;
import org.apache.hudi.common.model.HoodieAvroPayload;
import org.apache.hudi.common.model.HoodieTableType;
import org.apache.hudi.common.util.Option;
import org.apache.hudi.config.*;

/** No async-test-lib: writers with a table service beside them (cleaning and archiving, clustering, compaction). */
public final class Services {
    static final int WRITERS = Integer.getInteger("writers", 4);
    static final int COMMITS = Integer.getInteger("commits", 20);

    public static void main(String[] args) throws Exception {
        Consumer<HoodieWriteConfig.Builder> tight = b -> b
                .withCleanConfig(HoodieCleanConfig.newBuilder().retainCommits(2)
                        .withFailedWritesCleaningPolicy(org.apache.hudi.common.model.HoodieFailedWritesCleaningPolicy.LAZY).build())
                .withArchivalConfig(HoodieArchivalConfig.newBuilder().archiveCommitsWith(4, 5).build());
        Consumer<HoodieWriteConfig.Builder> separateFiles = b -> b
                .withCompactionConfig(HoodieCompactionConfig.newBuilder().compactionSmallFileSize(0).withMaxNumDeltaCommitsBeforeCompaction(1).build());
        for (int run = 0; run < Integer.getInteger("runs", 1); run++) {
            Plain.report("ownPartitions-cleanArchive" + run, () -> go("part", HoodieTableType.COPY_ON_WRITE, true, tight, null));
            Plain.report("clusteringBeside" + run, () -> go("clus", HoodieTableType.COPY_ON_WRITE, true, separateFiles, Services::cluster));
            Plain.report("compactionBeside-mor" + run, () -> go("mor", HoodieTableType.MERGE_ON_READ, true, separateFiles, Services::compact));
        }
        System.exit(0);
    }

    interface Service {
        boolean once(HoodieJavaWriteClient<HoodieAvroPayload> client) throws Exception;
    }

    static boolean cluster(HoodieJavaWriteClient<HoodieAvroPayload> client) throws Exception {
        Option<String> instant = client.scheduleClustering(Option.empty());
        if (!instant.isPresent()) return false;
        client.cluster(instant.get(), true);
        return true;
    }

    static boolean compact(HoodieJavaWriteClient<HoodieAvroPayload> client) throws Exception {
        Option<String> instant = client.scheduleCompaction(Option.empty());
        if (!instant.isPresent()) return false;
        client.compact(instant.get(), true);
        return true;
    }

    /** Each writer keeps its own partition and five keys, upserting a rising value; one new key every commit. */
    static String go(String name, HoodieTableType type, boolean ownPartitions, Consumer<HoodieWriteConfig.Builder> config, Service service) throws Exception {
        Lake lake = Lake.create(name, type);
        Map<String, Long> acked = new ConcurrentHashMap<>();
        String[] partitions = new String[WRITERS];
        for (int w = 0; w < WRITERS; w++) partitions[w] = "p" + w;
        try (HoodieJavaWriteClient<HoodieAvroPayload> seed = lake.writer(true, config)) {
            for (int w = 0; w < WRITERS; w++) {
                List<String> ids = new ArrayList<>();
                for (int k = 0; k < 5; k++) ids.add("p" + w + "/k" + k);
                Lake.upsert(seed, ids, 0);
                ids.forEach(id -> acked.put(id, 0L));
            }
        }
        AtomicInteger committed = new AtomicInteger(), served = new AtomicInteger(), serviceFailed = new AtomicInteger();
        Map<String, AtomicInteger> reasons = new ConcurrentHashMap<>();
        Set<String> failedKeys = ConcurrentHashMap.newKeySet();
        AtomicBoolean stop = new AtomicBoolean();
        ExecutorService pool = Executors.newFixedThreadPool(WRITERS + 1);
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < WRITERS; i++) {
            int w = i;
            fs.add(pool.submit(() -> {
                HoodieJavaWriteClient<HoodieAvroPayload> client = lake.writer(true, config);
                for (int c = 1; c <= COMMITS; c++) {
                    List<String> ids = new ArrayList<>();
                    for (int k = 0; k < 5; k++) ids.add("p" + w + "/k" + k);
                    ids.add("p" + w + "/new" + c);
                    try {
                        Lake.upsert(client, ids, c);
                        long v = c;
                        ids.forEach(id -> acked.put(id, v));
                        committed.incrementAndGet();
                    } catch (Throwable e) {
                        ids.forEach(failedKeys::add);
                        reasons.computeIfAbsent(key(e), k -> new AtomicInteger()).incrementAndGet();
                        client.close();
                        client = lake.writer(true, config);
                    }
                }
                client.close();
                return null;
            }));
        }
        Future<?> beside = service == null ? null : pool.submit(() -> {
            while (!stop.get()) {
                try (HoodieJavaWriteClient<HoodieAvroPayload> client = lake.writer(true, config)) {
                    if (service.once(client)) served.incrementAndGet();
                    else Thread.sleep(100);
                } catch (Throwable e) {
                    serviceFailed.incrementAndGet();
                    reasons.computeIfAbsent("service " + key(e), k -> new AtomicInteger()).incrementAndGet();
                    Thread.sleep(100);
                }
            }
            return null;
        });
        for (Future<?> f : fs) f.get();
        stop.set(true);
        if (beside != null) beside.get();
        pool.shutdown();
        if (type == HoodieTableType.MERGE_ON_READ) {
            try (HoodieJavaWriteClient<HoodieAvroPayload> client = lake.writer(true, config)) {
                while (compact(client)) served.incrementAndGet();
            }
        }
        return "commits acknowledged=" + committed + " of " + WRITERS * COMMITS + (service == null ? "" : " services done=" + served + " failed=" + serviceFailed) + " "
                + Plain.check(lake.read(partitions), acked, failedKeys) + " " + reasons;
    }

    static String key(Throwable e) {
        String m = Plain.brief(e).replaceAll("[0-9a-f]{8}-[0-9a-f-]+|[0-9]+", "N");
        return m.length() > 150 ? m.substring(0, 150) : m;
    }
}
