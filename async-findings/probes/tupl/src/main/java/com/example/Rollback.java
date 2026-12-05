package com.example;

import java.nio.file.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.cojen.tupl.*;

/**
 * One writer thread changes the same 8 records in transactions, every second one rolled back, while the main thread
 * calls checkpoint() once. The writer goes on for 50 ms, is stopped between two transactions, and the database is
 * closed and opened again, with 10 seconds for open() to return. Repeated with a new database each round.
 * -Dabort=false commits every transaction.
 */
public final class Rollback {
    public static void main(String[] args) throws Exception {
        int rounds = Integer.getInteger("rounds", 100);
        boolean abort = Boolean.parseBoolean(System.getProperty("abort", "true"));
        int hung = 0, opened = 0, wrong = 0, first = 0;
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(Integer.getInteger("seconds", 200));
        int round = 0;
        for (; round < rounds && System.nanoTime() < end && hung < Integer.getInteger("stopAfter", 1000); round++) {
            Path dir = Files.createDirectories(Path.of("target", "rollback", "r" + round + "-" + System.nanoTime()));
            var config = new DatabaseConfig().baseFile(dir.resolve("db").toFile()).durabilityMode(DurabilityMode.NO_FLUSH)
                    .minCacheSize(8L << 20).checkpointRate(-1, TimeUnit.SECONDS);
            Database db = Database.open(config);
            Index ix = db.openIndex("ix");
            for (int k = 0; k < 8; k++) ix.store(null, key(k), new byte[100]);
            db.checkpoint();
            var stop = new AtomicBoolean();
            var committed = new AtomicLong();
            var writer = new Thread(() -> {
                try {
                    for (long n = 1; !stop.get(); n++) {
                        Transaction txn = db.newTransaction();
                        for (int k = 0; k < 8; k++) ix.store(txn, key(k), value(n));
                        if (!abort || n % 2 == 0) {
                            txn.commit();
                            committed.set(n);
                        }
                        txn.reset();
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                }
            });
            writer.start();
            Thread.sleep(5 + ThreadLocalRandom.current().nextInt(30));
            db.checkpoint();
            Thread.sleep(50);
            stop.set(true);
            writer.join();
            db.close();
            var result = new CompletableFuture<Boolean>();
            var opener = new Thread(() -> {
                try (Database again = Database.open(config)) {
                    Index i = again.openIndex("ix");
                    boolean right = true;
                    for (int k = 0; k < 8; k++) right &= java.util.Arrays.equals(i.load(null, key(k)), value(committed.get()));
                    result.complete(right);
                } catch (Throwable e) {
                    e.printStackTrace();
                    result.complete(false);
                }
            });
            opener.setDaemon(true);
            opener.start();
            try {
                if (result.get(10, TimeUnit.SECONDS)) {
                    opened++;
                    for (var f : dir.toFile().listFiles()) f.delete();
                } else {
                    wrong++;
                    System.out.println("RESULT round " + round + ": opened with other content than the last commit " + committed + " in " + dir);
                }
            } catch (TimeoutException e) {
                hung++;
                if (first++ == 0) {
                    System.out.println("RESULT round " + round + ": open() had not returned after 10 s, files in " + dir + ", at "
                            + java.util.Arrays.stream(opener.getStackTrace()).filter(f -> f.getClassName().startsWith("org.cojen.tupl.core"))
                                    .limit(4).map(f -> f.getClassName().substring(f.getClassName().lastIndexOf('.') + 1) + "." + f.getMethodName()).toList());
                }
            }
        }
        System.out.println("RESULT rollbacks=" + abort + ": " + round + " rounds, opened with the committed content " + opened
                + ", open() hung " + hung + ", other content " + wrong);
        System.exit(0);
    }

    static byte[] key(int k) {
        return ("key" + k).getBytes();
    }

    static byte[] value(long n) {
        return n == 0 ? new byte[100] : String.format("%-100d", n).getBytes();
    }
}
