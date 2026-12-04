package com.example;

import static com.example.Lake.row;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.paimon.table.Table;
import org.apache.paimon.table.sink.*;

/** No async-test-lib: acknowledged commits must be in the table, once, while writers, compaction and expiry overlap. */
public final class Plain {
    static Lake lake;

    public static void main(String[] args) throws Exception {
        lake = Lake.create();
        for (int run = 0; run < Integer.getInteger("runs", 1); run++) {
            report("append" + run, n -> writers(n, 0, false, false));
            report("sumWriteOnly" + run, n -> writers(n, 2, false, false, "merge-engine", "aggregation", "fields.v.aggregate-function", "sum", "write-only", "true"));
            report("sumCompactor" + run, n -> writers(n, 2, true, false, "merge-engine", "aggregation", "fields.v.aggregate-function", "sum", "write-only", "true"));
            report("sumCompactorExpire" + run, n -> writers(n, 2, true, true, "merge-engine", "aggregation", "fields.v.aggregate-function", "sum", "write-only", "true",
                    "snapshot.num-retained.min", "2", "snapshot.num-retained.max", "3", "snapshot.time-retained", "1 ms"));
            report("sumAutoCompact" + run, n -> writers(n, 2, false, false, "merge-engine", "aggregation", "fields.v.aggregate-function", "sum", "num-sorted-run.compaction-trigger", "2"));
            report("appendCompactor" + run, n -> writers(n, 0, true, false, "write-only", "true", "compaction.min.file-num", "2"));
        }
        System.exit(0);
    }

    interface Scenario {
        String run(String name) throws Exception;
    }

    static void report(String name, Scenario s) {
        long t = System.currentTimeMillis();
        try {
            System.out.println("RESULT " + name + ": " + s.run(name) + " " + (System.currentTimeMillis() - t) + "ms");
        } catch (Throwable e) {
            System.out.println("RESULT " + name + ": FAILED " + brief(e));
            e.printStackTrace();
        }
    }

    /** Eight stream writers of their own commit user, each commit adds ten rows of value 1. */
    static String writers(String name, int buckets, boolean compactor, boolean expire, String... options) throws Exception {
        Table table = lake.table(name, buckets, options);
        AtomicLong acked = new AtomicLong();
        AtomicInteger failed = new AtomicInteger(), compactions = new AtomicInteger(), compactFailed = new AtomicInteger();
        Map<String, AtomicInteger> reasons = new ConcurrentHashMap<>();
        AtomicBoolean stop = new AtomicBoolean();
        ExecutorService pool = Executors.newFixedThreadPool(10);
        List<Future<?>> fs = new ArrayList<>();
        for (int w = 0; w < 8; w++) {
            int t = w;
            fs.add(pool.submit(() -> {
                StreamWriteBuilder b = lake.catalog.getTable(Lake.id(name)).newStreamWriteBuilder().withCommitUser("writer-" + t);
                StreamTableWrite write = b.newWrite();
                StreamTableCommit commit = b.newCommit();
                for (long c = 0; c < Integer.getInteger("commits", 25); c++) {
                    try {
                        for (int i = 0; i < 10; i++) {
                            int k = buckets > 0 ? ThreadLocalRandom.current().nextInt(50) : (int) (t * 100_000 + c * 10 + i);
                            if (buckets > 0) write.write(row(k, 1));
                            else write.write(row(k, 1), 0);
                        }
                        commit.commit(c, write.prepareCommit(false, c));
                        acked.addAndGet(10);
                    } catch (Throwable e) {
                        failed.incrementAndGet();
                        reasons.computeIfAbsent(brief(e).replaceAll("[0-9a-f]{8}-[0-9a-f-]+|[0-9]+", "N"), k -> new AtomicInteger()).incrementAndGet();
                        // a writer whose commit failed is thrown away, as a restarted job would be
                        write.close();
                        commit.close();
                        write = b.newWrite();
                        commit = b.newCommit();
                    }
                }
                write.close();
                commit.close();
                return null;
            }));
        }
        Future<?> compacting = compactor ? pool.submit(() -> {
            long id = 0;
            while (!stop.get()) {
                try {
                    compactOnce(name, id++);
                    compactions.incrementAndGet();
                } catch (Throwable e) {
                    compactFailed.incrementAndGet();
                    reasons.computeIfAbsent("compactor " + brief(e).replaceAll("[0-9a-f]{8}-[0-9a-f-]+|[0-9]+", "N"), k -> new AtomicInteger()).incrementAndGet();
                }
                pause(50);
            }
            return null;
        }) : null;
        Future<?> reading = pool.submit(() -> {
            long last = 0;
            while (!stop.get()) {
                try {
                    long now = lake.read(name)[0];
                    if (now < last) reasons.computeIfAbsent("reader saw the sum go down", k -> new AtomicInteger()).incrementAndGet();
                    last = now;
                } catch (Throwable e) {
                    reasons.computeIfAbsent("reader " + brief(e).replaceAll("[0-9a-f]{8}-[0-9a-f-]+|[0-9]+", "N"), k -> new AtomicInteger()).incrementAndGet();
                }
                pause(20);
            }
            return null;
        });
        for (Future<?> f : fs) f.get();
        stop.set(true);
        if (compacting != null) compacting.get();
        reading.get();
        pool.shutdown();
        long[] got = lake.read(name);
        return "acknowledged=" + acked + " sum=" + got[0] + " rows=" + got[1] + " failed commits=" + failed + (compactor ? " compactions=" + compactions + " failed=" + compactFailed : "")
                + " " + reasons;
    }

    /** What a dedicated compaction job does: a full compaction of every bucket that has files, committed. */
    static void compactOnce(String name, long id) throws Exception {
        org.apache.paimon.table.FileStoreTable t = (org.apache.paimon.table.FileStoreTable) lake.catalog.getTable(Lake.id(name));
        Table forced = t.copy(Map.of("write-only", "false"));
        StreamWriteBuilder b = forced.newStreamWriteBuilder().withCommitUser("compactor-" + id);
        try (StreamTableWrite write = b.newWrite(); StreamTableCommit commit = b.newCommit()) {
            var seen = new HashSet<String>();
            for (var split : forced.newReadBuilder().newScan().plan().splits()) {
                var d = (org.apache.paimon.table.source.DataSplit) split;
                if (seen.add(d.partition().hashCode() + ":" + d.bucket())) write.compact(d.partition(), d.bucket(), true);
            }
            commit.commit(0, write.prepareCommit(true, 0));
        }
    }

    static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static String brief(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        String m = e.getClass().getSimpleName() + ": " + e.getMessage() + (root == e ? "" : " / " + root.getClass().getSimpleName() + ": " + root.getMessage());
        m = m.replaceAll("\\s+", " ");
        return m.length() > 220 ? m.substring(0, 220) : m;
    }
}
