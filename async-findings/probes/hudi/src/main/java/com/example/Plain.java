package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.hudi.client.HoodieJavaWriteClient;
import org.apache.hudi.common.model.HoodieAvroPayload;

/** No async-test-lib: every commit that returned must be in the table, each key once, at its last acknowledged value. */
public final class Plain {
    static final int WRITERS = Integer.getInteger("writers", 4);
    static final int COMMITS = Integer.getInteger("commits", 15);

    public static void main(String[] args) throws Exception {
        for (int run = 0; run < Integer.getInteger("runs", 1); run++) {
            report("soloUpsert" + run, () -> writers("solo", 1, false, false));
            report("ownKeysSharedFileGroup" + run, () -> writers("shared", WRITERS, true, false));
            report("newKeys" + run, () -> writers("new", WRITERS, true, true));
        }
        System.exit(0);
    }

    static void report(String name, Callable<String> s) {
        long t = System.currentTimeMillis();
        try {
            System.out.println("RESULT " + name + ": " + s.call() + " " + (System.currentTimeMillis() - t) + "ms");
        } catch (Throwable e) {
            System.out.println("RESULT " + name + ": FAILED " + brief(e));
            e.printStackTrace();
        }
    }

    /** Writers own five keys each (seeded together, so they share a file group), or add new keys with every commit. */
    static String writers(String name, int writers, boolean occ, boolean newKeys) throws Exception {
        Lake lake = Lake.create(name);
        Map<String, Long> acked = new ConcurrentHashMap<>();
        try (HoodieJavaWriteClient<HoodieAvroPayload> seed = lake.writer(occ)) {
            List<String> all = new ArrayList<>();
            for (int w = 0; w < writers; w++) for (int k = 0; k < 5; k++) all.add("w" + w + "-k" + k);
            Lake.upsert(seed, all, 0);
            all.forEach(id -> acked.put(id, 0L));
        }
        AtomicInteger committed = new AtomicInteger();
        Map<String, AtomicInteger> reasons = new ConcurrentHashMap<>();
        Set<String> failedKeys = ConcurrentHashMap.newKeySet();
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < writers; i++) {
            int w = i;
            fs.add(pool.submit(() -> {
                HoodieJavaWriteClient<HoodieAvroPayload> client = lake.writer(occ);
                for (int c = 1; c <= COMMITS; c++) {
                    List<String> ids = new ArrayList<>();
                    for (int k = 0; k < 5; k++) ids.add(newKeys ? "w" + w + "-c" + c + "-k" + k : "w" + w + "-k" + k);
                    try {
                        Lake.upsert(client, ids, c);
                        long v = c;
                        ids.forEach(id -> acked.put(id, v));
                        committed.incrementAndGet();
                    } catch (Throwable e) {
                        ids.forEach(failedKeys::add);
                        reasons.computeIfAbsent(brief(e).replaceAll("[0-9a-f]{8}-[0-9a-f-]+|[0-9]+", "N"), k -> new AtomicInteger()).incrementAndGet();
                        // a writer whose commit failed is thrown away, as a restarted job would be
                        client.close();
                        client = lake.writer(occ);
                    }
                }
                client.close();
                return null;
            }));
        }
        for (Future<?> f : fs) f.get();
        pool.shutdown();
        return "commits acknowledged=" + committed + " of " + writers * COMMITS + " " + check(lake.read(), acked, failedKeys) + " " + reasons;
    }

    static String check(Map<String, List<Long>> rows, Map<String, Long> acked, Set<String> failedKeys) {
        int missing = 0, stale = 0, ahead = 0, duplicate = 0, unexpected = 0;
        for (var e : acked.entrySet()) {
            List<Long> got = rows.get(e.getKey());
            if (got == null) missing++;
            else if (Collections.max(got) < e.getValue()) stale++;
            else if (Collections.max(got) > e.getValue()) ahead++;
        }
        for (var e : rows.entrySet()) {
            if (e.getValue().size() > 1) duplicate++;
            if (!acked.containsKey(e.getKey())) unexpected++;
        }
        return "keys acknowledged=" + acked.size() + " missing=" + missing + " stale=" + stale + " newer than acknowledged=" + ahead + " duplicated=" + duplicate + " unacknowledged present=" + unexpected;
    }

    static String brief(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        String m = e.getClass().getSimpleName() + ": " + e.getMessage() + (root == e ? "" : " / " + root.getClass().getSimpleName() + ": " + root.getMessage());
        m = m.replaceAll("\\s+", " ");
        return m.length() > 220 ? m.substring(0, 220) : m;
    }
}
