package com.example;

import io.delta.kernel.*;
import io.delta.kernel.data.Row;
import io.delta.kernel.defaults.engine.DefaultEngine;
import io.delta.kernel.engine.Engine;
import io.delta.kernel.internal.InternalScanFileUtils;
import io.delta.kernel.types.IntegerType;
import io.delta.kernel.types.StructType;
import io.delta.kernel.utils.CloseableIterable;
import io.delta.kernel.utils.DataFileStatus;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.apache.hadoop.conf.Configuration;

/** An unpartitioned table on the local filesystem, written through the public Kernel API. */
public final class Tables {
    private Tables() {}

    public static Engine engine() {
        return DefaultEngine.create(new Configuration());
    }

    public static String create() throws Exception {
        Path dir = Files.createTempDirectory("delta-probe");
        Engine engine = engine();
        Table.forPath(engine, dir.toString())
                .createTransactionBuilder(engine, "probe", Operation.CREATE_TABLE)
                .withSchema(engine, new StructType().add("id", IntegerType.INTEGER))
                .build(engine)
                .commit(engine, CloseableIterable.emptyIterable());
        return dir.toString();
    }

    /** One blind append registering one data file; returns the version Kernel reports as committed. */
    public static long append(Engine engine, String path, String file) throws Exception {
        Table table = Table.forPath(engine, path);
        Transaction txn = table.createTransactionBuilder(engine, "probe", Operation.WRITE).build(engine);
        Row state = txn.getTransactionState(engine);
        DataFileStatus status = new DataFileStatus(
                table.getPath(engine) + "/" + file, 1L, System.currentTimeMillis(), Optional.empty());
        var actions = Transaction.generateAppendActions(
                engine, state, io.delta.kernel.internal.util.Utils.singletonCloseableIterator(status),
                Transaction.getWriteContext(engine, state, Map.of()));
        List<Row> rows = new ArrayList<>();
        while (actions.hasNext()) {
            rows.add(actions.next());
        }
        actions.close();
        CloseableIterable<Row> data = CloseableIterable.inMemoryIterable(
                io.delta.kernel.internal.util.Utils.toCloseableIterator(rows.iterator()));
        return txn.commit(engine, data).getVersion();
    }

    public static Set<String> files(String path) throws Exception {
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
