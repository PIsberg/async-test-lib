package com.example;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import org.rocksdb.*;

/** Pessimistic transactions on one key, and a snapshot read racing concurrent writers. */
public final class Txn {
    public static void main(String[] args) throws Exception {
        RocksDB.loadLibrary();
        int n = Integer.parseInt(args[0]), rounds = Integer.parseInt(args[1]);
        Path dir = Files.createTempDirectory("rockstxn");
        ExecutorService pool = Executors.newFixedThreadPool(n);

        try (Options opts = new Options().setCreateIfMissing(true);
             TransactionDBOptions tdbo = new TransactionDBOptions();
             TransactionDB db = TransactionDB.open(opts, tdbo, dir.resolve("p1").toString())) {
            byte[] key = "pk".getBytes();
            db.put(key, "0".getBytes());
            for (int i = 0; i < rounds; i++) {
                CyclicBarrier gate = new CyclicBarrier(n);
                List<Future<?>> f = new ArrayList<>();
                for (int t = 0; t < n; t++) {
                    f.add(pool.submit(() -> {
                        try {
                            gate.await();
                            try (WriteOptions wo = new WriteOptions();
                                 TransactionOptions to = new TransactionOptions();
                                 Transaction tx = db.beginTransaction(wo, to)) {
                                byte[] v = tx.getForUpdate(new ReadOptions(), key, true);
                                int cur = Integer.parseInt(new String(v));
                                tx.put(key, Integer.toString(cur + 1).getBytes());
                                tx.commit();
                            }
                        } catch (Throwable ignored) {
                        }
                    }));
                }
                for (var x : f) x.get(30, TimeUnit.SECONDS);
            }
            int finalVal = Integer.parseInt(new String(db.get(key)));
            System.out.println("RESULT pessimisticTxn writers=" + n + " rounds=" + rounds + " expected=" + (n * rounds)
                    + " actual=" + finalVal + " lost=" + ((n * rounds) - finalVal));
        }

        // Snapshot isolation: a reader takes a snapshot, writers keep incrementing; every read through
        // that snapshot during the writers' run must equal the value at the moment the snapshot was taken.
        try (Options opts = new Options().setCreateIfMissing(true);
             RocksDB db = RocksDB.open(opts, dir.resolve("snap1").toString())) {
            byte[] key = "sk".getBytes();
            db.put(key, "0".getBytes());
            AtomicInteger inconsistent = new AtomicInteger();
            AtomicInteger stop = new AtomicInteger();
            List<Future<?>> writers = new ArrayList<>();
            for (int t = 0; t < n; t++) {
                writers.add(pool.submit(() -> {
                    while (stop.get() == 0) {
                        try {
                            synchronized (db) {
                                int cur = Integer.parseInt(new String(db.get(key)));
                                db.put(key, Integer.toString(cur + 1).getBytes());
                            }
                        } catch (Exception ignored) {
                        }
                    }
                }));
            }
            Thread.sleep(20);
            for (int i = 0; i < rounds; i++) {
                Snapshot snap = db.getSnapshot();
                try (ReadOptions ro = new ReadOptions().setSnapshot(snap)) {
                    int at = Integer.parseInt(new String(db.get(ro, key)));
                    for (int j = 0; j < 20; j++) {
                        int now = Integer.parseInt(new String(db.get(ro, key)));
                        if (now != at) inconsistent.incrementAndGet();
                    }
                } finally {
                    db.releaseSnapshot(snap);
                }
            }
            stop.set(1);
            for (var w : writers) w.get(10, TimeUnit.SECONDS);
            System.out.println("RESULT snapshotIsolation writers=" + n + " rounds=" + rounds + " inconsistentReadsThroughOneSnapshot=" + inconsistent.get());
        }
        pool.shutdown();
    }
}
