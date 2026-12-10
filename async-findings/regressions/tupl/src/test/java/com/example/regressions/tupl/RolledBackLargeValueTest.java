package com.example.regressions.tupl;

// caught-by #1933: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import org.cojen.tupl.Database;
import org.cojen.tupl.DatabaseConfig;
import org.cojen.tupl.DurabilityMode;
import org.cojen.tupl.Index;
import org.cojen.tupl.Transaction;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

import static com.example.regressions.tupl.Runs.causeChain;
import static com.example.regressions.tupl.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cojen Tupl 1.9.1: a rolled back transaction replaces a large record with Tupl's own descriptor
 * bytes (async-findings report 89, defect 1, #1933). The transaction stores a short value under
 * the key of a 35,315-byte record and deletes it; after the rollback the record must hold the
 * large value again, and holds 121 bytes instead when the short value is 57 bytes long, the
 * length of the large value's descriptor. {@code Node.updateLeafValue} ORs the fragmented bit
 * into a one-byte header, where it is part of the length.
 *
 * <p>No race is needed, so every worker of the first round hits it, and the runner stops there;
 * the run under the runner is what a user's {@code @AsyncTest} would see. The twin is the same rollback with a 58-byte value, one
 * byte longer than the descriptor, which takes the path that allocates a new entry.
 */
class RolledBackLargeValueTest {

    /** The large value of the report's table, and the short length that breaks it. */
    private static final int LARGE = 35_315;
    private static final int DESCRIPTOR_LENGTH = 57;

    private static final AtomicLong KEYS = new AtomicLong();

    @TempDir
    static Path dir;
    static Database db;

    @BeforeAll
    static void open() throws IOException {
        db = Database.open(new DatabaseConfig().baseFile(dir.resolve("db").toFile())
                .durabilityMode(DurabilityMode.NO_FLUSH));
    }

    @AfterAll
    static void close() throws IOException {
        db.close();
    }

    private static byte[] large() {
        byte[] value = new byte[LARGE];
        for (int i = 0; i < LARGE; i++) {
            value[i] = (byte) ('A' + i % 26);
        }
        return value;
    }

    /**
     * One record of its own per body: store it, overwrite and delete it in a transaction, roll back.
     * Each short length has an index of its own, so the twin never shares a node with a record the
     * defect damaged (the report saw a later test fail on one shared index with LargeKeyException).
     */
    private static void rollBack(int shortLength) throws IOException {
        Index index = db.openIndex("records-" + shortLength);
        byte[] key = ("record-" + KEYS.incrementAndGet()).getBytes();
        byte[] large = large();
        index.store(null, key, large);
        Transaction txn = db.newTransaction();
        try {
            index.store(txn, key, new byte[shortLength]);
            index.delete(txn, key);
        } finally {
            txn.reset(); // rolled back
        }
        byte[] found = index.load(null, key);
        if (!Arrays.equals(large, found)) {
            throw new AssertionError("after the rollback the " + LARGE + "-byte record holds "
                    + (found == null ? "nothing" : found.length + " bytes"));
        }
    }

    @Test
    @Tag("async-finding-1933")
    void aRollbackOverAShortValueOfTheDescriptorsLengthReplacesTheRecord() {
        Throwable thrown = assertThrows(Throwable.class,
                () -> Usefulness.run(config(4, 5).build(), () -> rollBack(DESCRIPTOR_LENGTH)));
        assertTrue(causeChain(thrown).contains("record holds 121 bytes"), causeChain(thrown));
    }

    @Test
    void aRollbackOverAnyOtherLengthRestoresTheRecord() throws Throwable {
        Usefulness.run(config(4, 5).build(), () -> rollBack(DESCRIPTOR_LENGTH + 1));
    }
}
