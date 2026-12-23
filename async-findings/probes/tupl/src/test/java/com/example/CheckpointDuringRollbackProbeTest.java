package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.cojen.tupl.Database;
import org.cojen.tupl.DatabaseConfig;
import org.cojen.tupl.DurabilityMode;
import org.cojen.tupl.Index;
import org.cojen.tupl.Transaction;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AfterEachInvocation;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * Two threads per round on a new database: a writer changes the same 8 records in transactions, every second one
 * rolled back, and the other thread calls checkpoint() once while it does, then stops it. After the round the
 * database is closed normally and opened again: open() must return within 10 s with the last committed values.
 */
class CheckpointDuringRollbackProbeTest {
    static final AtomicInteger rounds = new AtomicInteger(), hung = new AtomicInteger(), wrong = new AtomicInteger();
    static volatile DatabaseConfig config;
    static volatile Database db;
    static volatile Index ix;
    static final AtomicBoolean stop = new AtomicBoolean();
    static final AtomicLong committed = new AtomicLong();
    static final AtomicInteger slot = new AtomicInteger();

    @BeforeEachInvocation
    void newDatabase() throws Exception {
        Path dir = Files.createDirectories(Path.of("target", "checkpoint-rollback", "r" + System.nanoTime()));
        config = new DatabaseConfig().baseFile(dir.resolve("db").toFile()).durabilityMode(DurabilityMode.NO_FLUSH)
                .minCacheSize(8L << 20).checkpointRate(-1, TimeUnit.SECONDS);   // only the explicit checkpoint
        db = Database.open(config);
        ix = db.openIndex("ix");
        for (int k = 0; k < 8; k++) ix.store(null, key(k), value(0));
        db.checkpoint();
        stop.set(false);
        committed.set(0);
    }

    @AsyncTest(threads = 2, invocations = 100, timeoutMs = 600_000, useVirtualThreads = false)
    void writeAndRollBackWhileACheckpointRuns() throws Exception {
        if (slot.getAndIncrement() % 2 == 0) {
            for (long n = 1; !stop.get(); n++) {
                Transaction txn = db.newTransaction();
                for (int k = 0; k < 8; k++) ix.store(txn, key(k), value(n));
                if (n % 2 == 0) {
                    txn.commit();
                    committed.set(n);
                }
                txn.reset();                 // a rollback when the transaction was not committed
            }
        } else {
            Thread.sleep(5 + ThreadLocalRandom.current().nextInt(30));
            db.checkpoint();
            Thread.sleep(50);
            stop.set(true);
        }
    }

    @AfterEachInvocation
    void closeAndOpenAgain() throws Exception {
        db.close();
        rounds.incrementAndGet();
        long last = committed.get();
        var result = new CompletableFuture<Boolean>();
        Thread opener = new Thread(() -> {
            try (Database again = Database.open(config)) {
                Index i = again.openIndex("ix");
                boolean right = true;
                for (int k = 0; k < 8; k++) right &= Arrays.equals(i.load(null, key(k)), value(last));
                result.complete(right);
            } catch (Throwable e) {
                result.complete(false);
            }
        });
        opener.setDaemon(true);
        opener.start();
        try {
            if (!result.get(10, TimeUnit.SECONDS)) wrong.incrementAndGet();
        } catch (TimeoutException e) {
            hung.incrementAndGet();          // open() is still waiting; the daemon thread is left behind
        }
    }

    @AfterAll
    static void everyDatabaseOpensAgain() {
        System.out.println("RESULT rounds=" + rounds + " openHung=" + hung + " otherContent=" + wrong);
        assertEquals(0, hung.get() + wrong.get(), "databases that did not open again with the committed values");
    }

    static byte[] key(int k) {
        return ("key" + k).getBytes();
    }

    static byte[] value(long n) {
        return n == 0 ? new byte[100] : String.format("%-100d", n).getBytes();
    }
}
