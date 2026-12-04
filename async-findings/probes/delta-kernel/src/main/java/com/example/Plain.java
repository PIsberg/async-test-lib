package com.example;

import io.delta.kernel.engine.Engine;
import io.delta.storage.HDFSLogStore;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.RawLocalFileSystem;

/** Plain Delta Kernel, no async-test-lib: is every append that commit() reported still in the table? */
public final class Plain {
    public static void main(String[] args) throws Exception {
        Configuration conf = new Configuration();
        var local = new org.apache.hadoop.fs.Path("file:///tmp");
        System.out.println(System.getProperty("os.name") + ", java " + System.getProperty("java.version") + ": file: resolves to "
                + local.getFileSystem(conf).getClass().getName() + ", instanceof RawLocalFileSystem = "
                + (local.getFileSystem(conf) instanceof RawLocalFileSystem));
        for (int run = 0; run < 3; run++) {
            appends(1, true);
            appends(2, true);
            appends(8, true);
            appends(8, false);
            logStore(8, true);
            logStore(8, false);
        }
        externallyLocked(8);
    }

    static void appends(int writers, boolean sharedEngine) throws Exception {
        String path = Tables.create();
        Engine common = Tables.engine();
        Map<String, Long> committed = new ConcurrentHashMap<>();
        Map<String, Integer> errors = new ConcurrentSkipListMap<>();
        run(writers, w -> {
            Engine engine = sharedEngine ? common : Tables.engine();
            for (int i = 0; i < 25; i++) {
                String file = "part-" + w + "-" + i + ".parquet";
                try {
                    committed.put(file, Tables.append(engine, path, file));
                } catch (Exception e) {
                    errors.merge(e.getClass().getSimpleName(), 1, Integer::sum);
                }
            }
        });
        report("appends writers=" + writers + " sharedEngine=" + sharedEngine, path, committed, errors);
    }

    static void externallyLocked(int writers) throws Exception {
        String path = Tables.create();
        Engine common = Tables.engine();
        Map<String, Long> committed = new ConcurrentHashMap<>();
        Map<String, Integer> errors = new ConcurrentSkipListMap<>();
        Object lock = new Object();
        run(writers, w -> {
            for (int i = 0; i < 25; i++) {
                String file = "part-" + w + "-" + i + ".parquet";
                try {
                    synchronized (lock) {
                        committed.put(file, Tables.append(common, path, file));
                    }
                } catch (Exception e) {
                    errors.merge(e.getClass().getSimpleName(), 1, Integer::sum);
                }
            }
        });
        report("appends under a caller's lock writers=" + writers, path, committed, errors);
    }

    static void report(String label, String path, Map<String, Long> committed, Map<String, Integer> errors) throws Exception {
        String readable = "readable";
        Set<String> files;
        try {
            files = Tables.files(path);
        } catch (Exception e) {
            Throwable root = e;
            while (root.getCause() != null) root = root.getCause();
            // Remove the checksum sidecars to see what the log itself holds.
            int removed = 0;
            try (var log = Files.list(java.nio.file.Path.of(path, "_delta_log"))) {
                for (var f : log.filter(f -> f.getFileName().toString().endsWith(".crc")).toList()) {
                    Files.delete(f);
                    removed++;
                }
            }
            readable = "UNREADABLE (" + root.getClass().getSimpleName() + "); after deleting " + removed + " .crc files";
            try {
                files = Tables.files(path);
            } catch (Exception again) {
                System.out.println(label + ": " + readable + " still unreadable: " + again.getMessage());
                return;
            }
        }
        Set<String> inTable = files;
        long missing = committed.keySet().stream().filter(f -> !inTable.contains(f)).count();
        long versions = new HashSet<>(committed.values()).size();
        System.out.println(label + ": " + readable + ", commitsReported=" + committed.size() + " distinctVersions=" + versions
                + " filesInTable=" + files.size() + " reportedButMissing=" + missing + " " + errors);
    }

    /** The primitive underneath: write(path, overwrite=false) must succeed for exactly one caller. */
    static void logStore(int writers, boolean sharedStore) throws Exception {
        Configuration conf = new Configuration();
        java.nio.file.Path dir = Files.createTempDirectory("logstore");
        HDFSLogStore common = new HDFSLogStore(conf);
        int rounds = 200;
        AtomicInteger[] winners = new AtomicInteger[rounds];
        Arrays.setAll(winners, i -> new AtomicInteger());
        Map<String, Integer> errors = new ConcurrentSkipListMap<>();
        CyclicBarrier each = new CyclicBarrier(writers);
        run(writers, w -> {
            HDFSLogStore store = sharedStore ? common : new HDFSLogStore(conf);
            for (int i = 0; i < rounds; i++) {
                each.await(60, TimeUnit.SECONDS);
                try {
                    store.write(new org.apache.hadoop.fs.Path(dir.toUri().toString() + "v" + i + ".json"),
                            List.of("writer " + w).iterator(), false, conf);
                    winners[i].incrementAndGet();
                } catch (Exception e) {
                    errors.merge(e.getClass().getSimpleName(), 1, Integer::sum);
                }
            }
        });
        long twice = Arrays.stream(winners).filter(n -> n.get() > 1).count();
        int total = Arrays.stream(winners).mapToInt(AtomicInteger::get).sum();
        System.out.println("HDFSLogStore.write(overwrite=false) writers=" + writers + " sharedStore=" + sharedStore + ": paths=" + rounds
                + " successes=" + total + " pathsWithMoreThanOneSuccess=" + twice + " " + errors);
    }

    interface Writer {
        void run(int w) throws Exception;
    }

    static void run(int threads, Writer body) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier start = new CyclicBarrier(threads);
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            int me = i;
            fs.add(pool.submit(() -> {
                start.await();
                body.run(me);
                return null;
            }));
        }
        for (Future<?> f : fs) {
            f.get(600, TimeUnit.SECONDS);
        }
        pool.shutdown();
    }
}
