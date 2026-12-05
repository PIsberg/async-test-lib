package com.example;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.cojen.tupl.*;

/**
 * Transfers on 8 threads while other threads checkpoint, compact the file, scan under repeatable read, and take online
 * snapshots which are restored and checked. At the end the database is closed, reopened and checked.
 */
public final class Bank {
    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("tupl");
        var config = Accounts.config(dir.resolve("db").toFile(), DurabilityMode.NO_FLUSH);
        Database db = Database.open(config);
        Accounts.create(db);
        db.checkpoint();
        Index ix = db.openIndex("accounts");
        var stop = new AtomicBoolean();
        var commits = new LongAdder();
        var refused = new LongAdder();
        var aborted = new LongAdder();
        var scans = new LongAdder();
        var checkpoints = new LongAdder();
        var compactions = new LongAdder();
        var snapshots = new LongAdder();
        var failures = new ConcurrentLinkedQueue<String>();
        var threads = new ArrayList<Thread>();
        for (int t = 0; t < Integer.getInteger("writers", 8); t++) {
            threads.add(task(stop, failures, "transfer", () -> {
                Transaction txn = db.newTransaction();
                try {
                    Accounts.transfer(ix, txn);
                    if (ThreadLocalRandom.current().nextInt(100) < Integer.getInteger("abort", 0)) {
                        aborted.increment();
                    } else {
                        txn.commit();
                        commits.increment();
                    }
                } catch (LockFailureException e) {
                    refused.increment();
                } finally {
                    txn.reset();
                }
            }));
        }
        if (Boolean.parseBoolean(System.getProperty("scan", "true"))) threads.add(task(stop, failures, "scan", () -> {
            Transaction txn = db.newTransaction();
            try {
                txn.lockMode(LockMode.REPEATABLE_READ);
                long total = Accounts.total(ix, txn);
                if (total != Accounts.ACCOUNTS * Accounts.START) throw new AssertionError("repeatable read scan total " + total);
                scans.increment();
            } catch (LockFailureException e) {
                refused.increment();
            } finally {
                txn.reset();
            }
        }));
        if (Boolean.parseBoolean(System.getProperty("checkpoint", "true"))) threads.add(task(stop, failures, "checkpoint", () -> {
            db.checkpoint();
            checkpoints.increment();
            Thread.sleep(20);
        }));
        if (Boolean.parseBoolean(System.getProperty("compact", "true"))) {
            threads.add(task(stop, failures, "compact", () -> {
                db.compactFile(null, 0.95);
                compactions.increment();
                Thread.sleep(50);
            }));
        }
        if (Boolean.parseBoolean(System.getProperty("snapshot", "true"))) {
            threads.add(task(stop, failures, "snapshot", () -> {
                File file = dir.resolve("snap").toFile();
                try (var snap = db.beginSnapshot(); var out = new FileOutputStream(file)) {
                    snap.writeTo(out);
                }
                var restoredConfig = Accounts.config(dir.resolve("restored" + snapshots.sum()).toFile(), DurabilityMode.NO_FLUSH);
                try (var in = new BufferedInputStream(new FileInputStream(file));
                     Database restored = Database.restoreFromSnapshot(restoredConfig, in)) {
                    String result = Accounts.check(restored);
                    if (!result.equals("total " + Accounts.ACCOUNTS * Accounts.START + " of " + Accounts.ACCOUNTS * Accounts.START + ", verify true")) {
                        throw new AssertionError("restored snapshot: " + result);
                    }
                    snapshots.increment();
                }
                for (var f : dir.toFile().listFiles((d, name) -> name.startsWith("restored"))) f.delete();
            }));
        }
        threads.forEach(Thread::start);
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(Integer.getInteger("seconds", 30));
        while (System.nanoTime() < end && failures.isEmpty()) Thread.sleep(100);
        stop.set(true);
        for (Thread t : threads) t.join(60_000);
        System.out.println("RESULT commits=" + commits + " rolled back on purpose=" + aborted + " refused=" + refused + " scans=" + scans + " checkpoints=" + checkpoints
                + " compactions=" + compactions + " snapshots restored=" + snapshots + " failures=" + failures.size());
        failures.stream().limit(5).forEach(f -> System.out.println("RESULT   " + f));
        System.out.println("RESULT before close: " + Accounts.check(db));
        db.close();
        Database again = Database.open(config);
        System.out.println("RESULT after reopen: " + Accounts.check(again));
        again.close();
        System.exit(0);
    }

    interface Step {
        void run() throws Exception;
    }

    static Thread task(AtomicBoolean stop, Queue<String> failures, String name, Step step) {
        var t = new Thread(() -> {
            while (!stop.get()) {
                try {
                    step.run();
                } catch (Throwable e) {
                    var trace = new StringWriter();
                    e.printStackTrace(new PrintWriter(trace));
                    failures.add(name + ": " + e + " | " + trace.toString().lines().skip(1).limit(6).map(String::strip).toList());
                    stop.set(true);
                }
            }
        }, name);
        t.setDaemon(true);
        return t;
    }
}
