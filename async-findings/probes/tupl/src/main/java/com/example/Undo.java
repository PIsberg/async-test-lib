package com.example;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.cojen.tupl.*;

/**
 * Every thread owns its own keys, so no two threads ever touch the same record and each knows exactly what its keys
 * must hold. A thread stores new values under a few of its keys in a transaction, commits or rolls back, and reads its
 * keys again. Automatic checkpoints are off; nothing else runs.
 *
 * -Dthreads=8 -Dkeys=40 -Dabort=30 (percent rolled back) -Dmax=40000 (largest value) -Dseconds=60 -Dcheckpoints=false
 */
public final class Undo {
    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 8), keys = Integer.getInteger("keys", 40),
                abort = Integer.getInteger("abort", 30), max = Integer.getInteger("max", 40_000);
        Path dir = Files.createTempDirectory("tuplundo");
        var config = new DatabaseConfig().baseFile(dir.resolve("db").toFile()).durabilityMode(DurabilityMode.NO_FLUSH)
                .minCacheSize(Long.getLong("cache", 64L << 20));
        boolean checkpoints = Boolean.getBoolean("checkpoints");
        if (!checkpoints) config.checkpointRate(-1, TimeUnit.SECONDS);
        Database db = Database.open(config);
        Index ix = db.openIndex("ix");
        var expected = new int[threads][keys];
        for (int t = 0; t < threads; t++) {
            for (int k = 0; k < keys; k++) {
                expected[t][k] = 1 + k;
                ix.store(null, key(t, k), value(1 + k));
            }
        }
        var stop = new AtomicBoolean();
        var commits = new LongAdder();
        var rollbacks = new LongAdder();
        var wrong = new ConcurrentLinkedQueue<String>();
        var workers = new ArrayList<Thread>();
        for (int t = 0; t < threads; t++) {
            int me = t;
            var worker = new Thread(() -> {
                var r = ThreadLocalRandom.current();
                try {
                    while (!stop.get()) {
                        var changed = new HashMap<Integer, Integer>();
                        Transaction txn = db.newTransaction();
                        for (int i = r.nextInt(3); i >= 0; i--) {
                            int k = r.nextInt(keys), length = 1 + r.nextInt(r.nextInt(100) < Integer.getInteger("frag", 30) ? max : 1500);
                            ix.store(txn, key(me, k), value(length));
                            changed.put(k, length);
                        }
                        boolean rollback = r.nextInt(100) < abort;
                        if (rollback) rollbacks.increment();
                        else {
                            txn.commit();
                            commits.increment();
                        }
                        txn.reset();
                        if (!rollback) changed.forEach((k, length) -> expected[me][k] = length);
                        for (int k : changed.keySet()) {
                            check(ix, me, k, expected[me][k], rollback ? "after a rollback" : "after a commit");
                        }
                        int k = r.nextInt(keys);
                        check(ix, me, k, expected[me][k], "at a later read");
                    }
                } catch (Throwable e) {
                    wrong.add("thread " + me + ": " + e);
                    stop.set(true);
                }
            });
            worker.setDaemon(true);
            workers.add(worker);
        }
        workers.forEach(Thread::start);
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(Integer.getInteger("seconds", 60));
        while (System.nanoTime() < end && wrong.isEmpty()) Thread.sleep(100);
        stop.set(true);
        for (Thread w : workers) w.join(20_000);
        System.out.println("RESULT threads=" + threads + " abort=" + abort + "% max=" + max + " checkpoints=" + checkpoints + ": commits=" + commits
                + " rollbacks=" + rollbacks + " wrong=" + wrong.size());
        wrong.stream().limit(4).forEach(w -> System.out.println("RESULT   " + w));
        System.exit(0);
    }

    static void check(Index ix, int thread, int k, int length, String when) {
        try {
            byte[] found = ix.load(null, key(thread, k));
            if (!Arrays.equals(found, value(length))) {
                throw new AssertionError("key " + thread + "/" + k + " " + when + ": expected " + length + " bytes of " + (byte) length
                        + ", found " + (found == null ? "no record" : found.length + " bytes starting " + Arrays.toString(Arrays.copyOf(found, 6))));
            }
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    static byte[] key(int thread, int k) {
        return String.format("t%02d-key%04d", thread, k).getBytes();
    }

    /** The content follows from the length alone. */
    static byte[] value(int length) {
        var b = new byte[length];
        Arrays.fill(b, (byte) length);
        return b;
    }
}
