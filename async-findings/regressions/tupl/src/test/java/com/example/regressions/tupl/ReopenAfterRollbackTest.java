package com.example.regressions.tupl;

// caught-by #1934: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import org.cojen.tupl.Database;
import org.cojen.tupl.DatabaseConfig;
import org.cojen.tupl.DurabilityMode;
import org.cojen.tupl.Index;
import org.cojen.tupl.Transaction;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static com.example.regressions.tupl.Runs.causeChain;
import static com.example.regressions.tupl.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cojen Tupl 1.9.1: a checkpoint taken while a transaction rolls back leaves a database that
 * {@code Database.open} never returns from, after a normal {@code close()} (async-findings report
 * 89, defect 2, #1934). {@code LocalTransaction.doRollbackAll} writes the rollback record, undoes,
 * and unregisters the undo log without holding the commit lock across the three; a checkpoint in
 * between stores the undo log as unfinished, and recovery waits forever on the locks it holds.
 *
 * <p>Each round has its own database and two workers: one changes the same 8 records in
 * transactions, every second one rolled back; the other checkpoints once and stops it. Then the
 * database is closed and opened again, with 10 seconds for {@code open} to return. The report saw
 * 11 hangs in 69 rounds; the runner stops at the first failing round, so the 200-round cap costs
 * time only when the defect does not show. The twin commits every transaction and must reopen every time.
 */
class ReopenAfterRollbackTest {

    private static final int RECORDS = 8;
    private static final long OPEN_SECONDS = 10;

    /**
     * Well past the 100 ms a round writes for. With one thread nobody stops the writer, and one that
     * wrote until the run timed out filled the CI runner's disk (#2216). Short enough that reopening
     * replays it well within {@link #OPEN_SECONDS}, or a slow machine would pass that off as the hang.
     */
    private static final long WRITE_SECONDS = 1;

    /**
     * Not a {@code @TempDir}: a hung {@code open} keeps its round's files open for the rest of the
     * JVM, and JUnit fails the test when it cannot delete them. Rounds that reopened are deleted.
     */
    private final Path dir = Path.of("target", "reopen-after-rollback", Long.toString(System.nanoTime()));

    /** One round's database and the writer's state; both workers of the round share it. */
    private record Round(DatabaseConfig config, Database db, Index index, AtomicBoolean stop, AtomicLong committed) {
    }

    private Round newRound(int n) {
        try {
            DatabaseConfig config = new DatabaseConfig().baseFile(dir.resolve("r" + n).resolve("db").toFile())
                    .createFilePath(true).durabilityMode(DurabilityMode.NO_FLUSH)
                    .minCacheSize(8L << 20).checkpointRate(-1, TimeUnit.SECONDS);
            Database db = Database.open(config);
            Index index = db.openIndex("records");
            for (int k = 0; k < RECORDS; k++) {
                index.store(null, key(k), value(0));
            }
            db.checkpoint();
            return new Round(config, db, index, new AtomicBoolean(), new AtomicLong());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static byte[] key(int k) {
        return ("key" + k).getBytes();
    }

    private static byte[] value(long n) {
        return n == 0 ? new byte[100] : String.format("%-100d", n).getBytes();
    }

    private void run(boolean rollBack, int rounds) throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        Map<Integer, Round> byRound = new ConcurrentHashMap<>();
        Usefulness.run(config(2, rounds).build(), () -> {
            int body = bodies.getAndIncrement();
            Round round = byRound.computeIfAbsent(body / 2, this::newRound);
            Usefulness.meet(); // both workers have the round's database
            if (body % 2 == 0) {
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(WRITE_SECONDS);
                for (long n = 1; !round.stop().get() && System.nanoTime() < end; n++) {
                    Transaction txn = round.db().newTransaction();
                    try {
                        for (int k = 0; k < RECORDS; k++) {
                            round.index().store(txn, key(k), value(n));
                        }
                        if (!rollBack || n % 2 == 0) {
                            txn.commit();
                            round.committed().set(n);
                        }
                    } finally {
                        txn.reset();
                    }
                }
            } else {
                try {
                    Thread.sleep(5 + ThreadLocalRandom.current().nextInt(30));
                    round.db().checkpoint();
                    Thread.sleep(50);
                } finally {
                    round.stop().set(true);
                }
            }
            Usefulness.meet(); // the writer has stopped between two transactions
            if (body % 2 == 0) {
                round.db().close();
                reopen(round, body / 2);
                deleteRound(dir.resolve("r" + body / 2));
            }
        });
    }

    /** Opens the closed database on a thread of its own, since a hung open never returns. */
    private static void reopen(Round round, int n) throws Exception {
        CompletableFuture<String> content = new CompletableFuture<>();
        Thread opener = new Thread(() -> {
            try {
                String wrong = "";
                try (Database again = Database.open(round.config())) {
                    Index index = again.openIndex("records");
                    for (int k = 0; k < RECORDS; k++) {
                        if (!Arrays.equals(index.load(null, key(k)), value(round.committed().get()))) {
                            wrong += " key" + k;
                        }
                    }
                }
                content.complete(wrong); // after close, so the round's files can be deleted
            } catch (Throwable e) {
                content.completeExceptionally(e);
            }
        }, "reopen-round-" + n);
        opener.setDaemon(true); // a hung open is left behind; it must not keep the JVM alive
        opener.start();
        String wrong;
        try {
            wrong = content.get(OPEN_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new AssertionError("Database.open had not returned after " + OPEN_SECONDS + " s in round " + n);
        }
        if (!wrong.isEmpty()) {
            throw new AssertionError("round " + n + " reopened without its last commit on" + wrong);
        }
    }

    private static void deleteRound(Path roundDir) throws IOException {
        try (var files = java.nio.file.Files.list(roundDir)) {
            for (Path f : files.toList()) {
                java.nio.file.Files.delete(f);
            }
        }
        java.nio.file.Files.delete(roundDir);
    }

    @Test
    @Tag("async-finding-1934")
    void aCheckpointDuringARollbackLeavesADatabaseThatNeverOpens() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(true, 200));
        assertTrue(causeChain(thrown).contains("Database.open had not returned"), causeChain(thrown));
    }

    @Test
    void withoutRollbacksEveryRoundReopens() throws Throwable {
        run(false, 40);
    }
}
