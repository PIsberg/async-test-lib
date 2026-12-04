package com.example;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import org.rocksdb.*;

/**
 * N threads race on one RocksDB instance: plain put/get for a counter key (no RocksDB transaction,
 * the DB's own concurrent-write guarantee only), and separately a WriteBatch of two puts that must
 * land atomically, and an OptimisticTransaction doing a read-then-write on one key.
 */
public final class Plain {
    public static void main(String[] args) throws Exception {
        RocksDB.loadLibrary();
        int n = Integer.parseInt(args[0]), rounds = Integer.parseInt(args[1]);
        Path dir = Files.createTempDirectory("rocksprobe");
        ExecutorService pool = Executors.newFixedThreadPool(n);
        int counterWrong = 0, batchPartial = 0, otxLostUpdate = 0, otxConflictsSeen = 0, errors = 0;
        try (Options opts = new Options().setCreateIfMissing(true);
             RocksDB db = RocksDB.open(opts, dir.resolve("db1").toString())) {
            byte[] key = "counter".getBytes();
            db.put(key, "0".getBytes());
            for (int i = 0; i < rounds; i++) {
                CyclicBarrier gate = new CyclicBarrier(n);
                List<Future<?>> f = new ArrayList<>();
                AtomicInteger errs = new AtomicInteger();
                for (int t = 0; t < n; t++) {
                    f.add(pool.submit(() -> {
                        try {
                            gate.await();
                            synchronized (Plain.class) { } // no-op; db itself is the only guard
                            byte[] v = db.get(key);
                            int cur = Integer.parseInt(new String(v));
                            db.put(key, Integer.toString(cur + 1).getBytes());
                        } catch (Throwable e) {
                            errs.incrementAndGet();
                        }
                    }));
                }
                for (var x : f) x.get(30, TimeUnit.SECONDS);
                errors += errs.get();
            }
            int finalVal = Integer.parseInt(new String(db.get(key)));
            int expected = n * rounds;
            boolean lostAny = finalVal != expected;
            System.out.println("RESULT plainPutGet writers=" + n + " rounds=" + rounds + " expected=" + expected
                    + " actual=" + finalVal + " lost=" + (expected - finalVal) + " errors=" + errors);
        }

        // WriteBatch: two puts in one batch must both land or neither
        try (Options opts = new Options().setCreateIfMissing(true);
             RocksDB db = RocksDB.open(opts, dir.resolve("db2").toString())) {
            for (int i = 0; i < rounds; i++) {
                final int r = i;
                CyclicBarrier gate = new CyclicBarrier(n);
                List<Future<?>> f = new ArrayList<>();
                for (int t = 0; t < n; t++) {
                    final int tt = t;
                    f.add(pool.submit(() -> {
                        try {
                            gate.await();
                            try (WriteBatch wb = new WriteBatch(); WriteOptions wo = new WriteOptions()) {
                                wb.put(("a" + r + "-" + tt).getBytes(), "1".getBytes());
                                wb.put(("b" + r + "-" + tt).getBytes(), "1".getBytes());
                                db.write(wo, wb);
                            }
                        } catch (Exception ignored) {
                        }
                    }));
                }
                for (var x : f) x.get(30, TimeUnit.SECONDS);
                for (int t = 0; t < n; t++) {
                    boolean a = db.get(("a" + r + "-" + t).getBytes()) != null;
                    boolean b = db.get(("b" + r + "-" + t).getBytes()) != null;
                    if (a != b) batchPartial++;
                }
            }
            System.out.println("RESULT writeBatch writers=" + n + " rounds=" + rounds + " roundsWithAPartialBatch=" + batchPartial);
        }

        // OptimisticTransaction: read-then-increment on one key; a losing writer must retry or fail, never overwrite blindly
        try (Options opts = new Options().setCreateIfMissing(true);
             OptimisticTransactionDB otxDb = OptimisticTransactionDB.open(opts, dir.resolve("db3").toString())) {
            byte[] key = "otx".getBytes();
            otxDb.put(key, "0".getBytes());
            int lost = 0, conflicts = 0;
            for (int i = 0; i < rounds; i++) {
                CyclicBarrier gate = new CyclicBarrier(n);
                List<Future<?>> f = new ArrayList<>();
                AtomicInteger roundConflicts = new AtomicInteger();
                AtomicInteger roundCommits = new AtomicInteger();
                for (int t = 0; t < n; t++) {
                    f.add(pool.submit(() -> {
                        try {
                            gate.await();
                            try (WriteOptions wo = new WriteOptions();
                                 OptimisticTransactionOptions oto = new OptimisticTransactionOptions();
                                 Transaction tx = otxDb.beginTransaction(wo, oto)) {
                                byte[] v = tx.getForUpdate(new ReadOptions(), key, true);
                                int cur = Integer.parseInt(new String(v));
                                tx.put(key, Integer.toString(cur + 1).getBytes());
                                tx.commit();
                                roundCommits.incrementAndGet();
                            } catch (RocksDBException e) {
                                roundConflicts.incrementAndGet();
                            }
                        } catch (Throwable ignored) {
                        }
                    }));
                }
                for (var x : f) x.get(30, TimeUnit.SECONDS);
                conflicts += roundConflicts.get();
            }
            int finalVal = Integer.parseInt(new String(otxDb.get(new ReadOptions(), key)));
            int expectedCommits = (n * rounds) - conflicts;
            System.out.println("RESULT optimisticTxn writers=" + n + " rounds=" + rounds + " conflictsReported=" + conflicts
                    + " finalValue=" + finalVal + " expectedIfEveryNonConflictCommitted=" + expectedCommits
                    + " matches=" + (finalVal == expectedCommits));
        }
        pool.shutdown();
    }
}
