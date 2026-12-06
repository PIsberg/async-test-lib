package com.example.regressions.deltakernel;

import io.delta.kernel.Operation;
import io.delta.kernel.Snapshot;
import io.delta.kernel.Table;
import io.delta.kernel.Transaction;
import io.delta.kernel.data.Row;
import io.delta.kernel.defaults.engine.DefaultEngine;
import io.delta.kernel.engine.Engine;
import io.delta.kernel.internal.InternalScanFileUtils;
import io.delta.kernel.internal.util.Utils;
import io.delta.kernel.types.IntegerType;
import io.delta.kernel.types.StructType;
import io.delta.kernel.utils.CloseableIterable;
import io.delta.kernel.utils.CloseableIterator;
import io.delta.kernel.utils.DataFileStatus;
import org.apache.hadoop.conf.Configuration;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * An unpartitioned Delta table on the local filesystem, written and read through the public Kernel
 * API, as in the probe of async-findings report 76. Tables go under {@code target/}, never a JUnit
 * {@code @TempDir}: a table left unreadable keeps its files, and the build should keep them to look at.
 */
final class DeltaTables {

    private DeltaTables() { /* static helpers */ }

    /** An engine over a default Hadoop configuration, so {@code file:} resolves to Hadoop's checksummed {@code LocalFileSystem}. */
    static Engine engine() {
        return DefaultEngine.create(new Configuration());
    }

    /** A new empty table with one integer column, at version 0. */
    static String create(String name) throws Exception {
        Path root = Path.of("target", "delta-tables").toAbsolutePath();
        Files.createDirectories(root);
        Path dir = Files.createTempDirectory(root, name);
        Engine engine = engine();
        Table.forPath(engine, dir.toString())
                .createTransactionBuilder(engine, "regression", Operation.CREATE_TABLE)
                .withSchema(engine, new StructType().add("id", IntegerType.INTEGER))
                .build(engine)
                .commit(engine, CloseableIterable.emptyIterable());
        return dir.toString();
    }

    /** A blind append whose transaction has read its snapshot and not yet committed. */
    interface Pending {
        /** Commits the append and returns the version {@code commit} reports. */
        long commit() throws Exception;
    }

    /**
     * Prepares one blind append registering {@code files} data files named {@code <file>-<n>.parquet}.
     * The transaction reads its snapshot here, so callers that prepare together and then commit
     * together all try to write the same next log version.
     */
    static Pending prepare(Engine engine, String path, String file, int files) throws Exception {
        Table table = Table.forPath(engine, path);
        Transaction txn = table.createTransactionBuilder(engine, "regression", Operation.WRITE).build(engine);
        Row state = txn.getTransactionState(engine);
        List<DataFileStatus> statuses = new ArrayList<>();
        for (int i = 0; i < files; i++) {
            statuses.add(new DataFileStatus(table.getPath(engine) + "/" + file + "-" + i + ".parquet", 1L, System.currentTimeMillis(), Optional.empty()));
        }
        List<Row> rows = new ArrayList<>();
        try (CloseableIterator<Row> actions = Transaction.generateAppendActions(engine, state,
                Utils.toCloseableIterator(statuses.iterator()), Transaction.getWriteContext(engine, state, Map.of()))) {
            while (actions.hasNext()) {
                rows.add(actions.next());
            }
        }
        return () -> txn.commit(engine, CloseableIterable.inMemoryIterable(Utils.toCloseableIterator(rows.iterator()))).getVersion();
    }

    /** The data file names the latest snapshot holds; throws when the log cannot be read. */
    static Set<String> files(String path) throws Exception {
        Engine engine = engine();
        Snapshot snapshot = Table.forPath(engine, path).getLatestSnapshot(engine);
        Set<String> out = new HashSet<>();
        try (var batches = snapshot.getScanBuilder().build().getScanFiles(engine)) {
            while (batches.hasNext()) {
                try (var rows = batches.next().getRows()) {
                    while (rows.hasNext()) {
                        String p = InternalScanFileUtils.getAddFileStatus(rows.next()).getPath();
                        out.add(p.substring(p.lastIndexOf('/') + 1));
                    }
                }
            }
        }
        return out;
    }
}
