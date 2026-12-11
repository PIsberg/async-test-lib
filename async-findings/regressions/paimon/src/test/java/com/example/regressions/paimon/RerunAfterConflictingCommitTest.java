package com.example.regressions.paimon;

// caught-by #1919: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import org.apache.paimon.catalog.Catalog;
import org.apache.paimon.catalog.CatalogContext;
import org.apache.paimon.catalog.CatalogFactory;
import org.apache.paimon.catalog.Identifier;
import org.apache.paimon.data.GenericRow;
import org.apache.paimon.data.InternalRow;
import org.apache.paimon.fs.Path;
import org.apache.paimon.reader.RecordReader;
import org.apache.paimon.schema.Schema;
import org.apache.paimon.table.sink.BatchTableCommit;
import org.apache.paimon.table.sink.BatchTableWrite;
import org.apache.paimon.table.sink.BatchWriteBuilder;
import org.apache.paimon.table.source.ReadBuilder;
import org.apache.paimon.types.DataTypes;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static com.example.regressions.paimon.Runs.causeChain;
import static com.example.regressions.paimon.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache Paimon 2.1.1: a batch {@code BatchTableCommit.commit()} that throws
 * {@code File deletion conflicts detected! Give up committing.} has already published its rows, so
 * a job run again after the failure puts them in the table twice (async-findings report 82, #1919).
 * One commit can publish two snapshots, the new files ({@code APPEND}) and then the writer's own
 * compaction ({@code COMPACT}); when another job compacted the same files in between, the second
 * one throws and the first stays.
 *
 * <p>The table is a primary key table with a sum aggregation on {@code v} and
 * {@code num-sorted-run.compaction-trigger=2}, the report's first table. Eight workers each run one
 * batch job a round, ten rows of value 1, and run it again while its commit throws that conflict,
 * as the Paimon documentation asks ("the job must recover or recompute"). The invariant: after
 * every round the table sums to 10 for each job whose commit returned. The report saw 1,280 to
 * 1,790 for 800 expected over ten rounds; here the first or second round of 20 is usually wrong,
 * and the runner stops at the first failing round. The twin is the same workload on a
 * {@code write-only=true} table, the configuration Paimon documents for several writers: commits
 * then add files and never compact, so none conflicts, and 80 jobs sum to exactly 800.
 *
 * <p>Files are written as Avro: Paimon's Parquet and ORC writers need Hadoop's
 * {@code Configuration} on the class path, and the defect is in the commit, not the file format, so
 * the build carries no Hadoop jar. The warehouse is a local directory under {@code target/}. Paimon
 * sends nothing over the network for a filesystem catalog.
 */
class RerunAfterConflictingCommitTest {

    private static final int THREADS = 8;
    private static final int ROWS = 10;
    private static final String CONFLICT = "File deletion conflicts detected";

    /** Runs the jobs; returns {jobs whose commit returned, commits that threw the conflict}. */
    private static long[] run(boolean writeOnly, int rounds) throws Throwable {
        java.nio.file.Path dir = Files.createDirectories(java.nio.file.Path.of("target", "paimon-warehouse",
                (writeOnly ? "write-only-" : "compacting-") + System.nanoTime()));
        Identifier id = Identifier.create("db", "t");
        AtomicLong jobs = new AtomicLong();
        AtomicInteger conflicts = new AtomicInteger();
        AtomicReference<String> thrownByCommit = new AtomicReference<>();
        AtomicInteger bodies = new AtomicInteger();
        try (Catalog catalog = CatalogFactory.createCatalog(CatalogContext.create(new Path(dir.toAbsolutePath().toUri())))) {
            catalog.createDatabase("db", true);
            Schema.Builder schema = Schema.newBuilder().column("k", DataTypes.INT()).column("v", DataTypes.BIGINT())
                    .primaryKey("k").option("bucket", "1").option("file.format", "avro")
                    .option("merge-engine", "aggregation").option("fields.v.aggregate-function", "sum")
                    .option("num-sorted-run.compaction-trigger", "2");
            if (writeOnly) {
                schema.option("write-only", "true");
            }
            catalog.createTable(id, schema.build(), false);
            Usefulness.run(config(THREADS, rounds).build(), () -> {
                int body = bodies.getAndIncrement();
                runJob(catalog, id, conflicts, thrownByCommit);
                jobs.incrementAndGet();
                Usefulness.meet(); // every job of the round has committed
                if (body % THREADS == 0) {
                    long expected = jobs.get() * ROWS;
                    long sum = sum(catalog, id);
                    if (sum > expected) {
                        throw new AssertionError("after round " + body / THREADS + " the table holds rows of a commit that threw: "
                                + jobs.get() + " batch jobs returned, so it should sum to " + expected + ", but it sums to " + sum
                                + "; " + conflicts.get() + " commits threw '" + thrownByCommit.get() + "' and were run again");
                    }
                    if (sum < expected) {
                        throw new AssertionError("after round " + body / THREADS + " the table lost rows: "
                                + jobs.get() + " batch jobs returned, so it should sum to " + expected + ", but it sums to " + sum);
                    }
                }
            });
        }
        return new long[] {jobs.get(), conflicts.get()};
    }

    /** One batch job: ten rows of value 1 in one commit, run again while the commit throws the conflict. */
    private static void runJob(Catalog catalog, Identifier id, AtomicInteger conflicts, AtomicReference<String> thrownByCommit)
            throws Exception {
        for (int attempt = 0; attempt < 50; attempt++) {
            BatchWriteBuilder builder = catalog.getTable(id).newBatchWriteBuilder();
            try (BatchTableWrite write = builder.newWrite(); BatchTableCommit commit = builder.newCommit()) {
                for (int k = 0; k < ROWS; k++) {
                    write.write(GenericRow.of(k, 1L));
                }
                var messages = write.prepareCommit();
                try {
                    commit.commit(messages);
                    return;
                } catch (RuntimeException e) {
                    // Paimon throws a plain RuntimeException for this conflict; anything else is not it
                    if (e.getClass() != RuntimeException.class || e.getMessage() == null || !e.getMessage().startsWith(CONFLICT)) {
                        throw e;
                    }
                    conflicts.incrementAndGet();
                    thrownByCommit.compareAndSet(null, e.getMessage());
                }
            }
        }
        throw new AssertionError("a batch job never committed in 50 attempts");
    }

    private static long sum(Catalog catalog, Identifier id) throws Exception {
        ReadBuilder read = catalog.getTable(id).newReadBuilder();
        long[] total = new long[1];
        try (RecordReader<InternalRow> reader = read.newRead().createReader(read.newScan().plan())) {
            reader.forEachRemaining(row -> total[0] += row.getLong(1));
        }
        return total[0];
    }

    @Test
    @Tag("async-finding-1919")
    void aJobRunAgainAfterACommitThatThrewDoublesItsRows() {
        Throwable thrown = assertThrows(AssertionError.class, () -> run(false, 20));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("the table holds rows of a commit that threw")
                && chain.contains("File deletion conflicts detected! Give up committing."), chain);
    }

    @Test
    void writeOnlyCommitsNeverConflictAndEveryJobIsThereOnce() throws Throwable {
        long[] done = run(true, 10);
        assertEquals(THREADS * 10L, done[0], "jobs whose commit returned");
        assertEquals(0L, done[1], "commits that threw '" + CONFLICT + "'");
    }
}
