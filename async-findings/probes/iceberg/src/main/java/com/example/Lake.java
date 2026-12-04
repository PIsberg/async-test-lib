package com.example;

import java.util.*;

import org.apache.iceberg.*;
import org.apache.iceberg.catalog.Namespace;
import org.apache.iceberg.catalog.TableIdentifier;
import org.apache.iceberg.io.CloseableIterable;
import org.apache.iceberg.jdbc.JdbcCatalog;
import org.apache.iceberg.types.Types;

/** Tables in a JDBC catalog with in-memory metadata files; data files are declared, never written. */
public final class Lake {
    public static final Schema SCHEMA = new Schema(Types.NestedField.required(1, "id", Types.LongType.get()));

    public static JdbcCatalog catalog(String url, String user, String warehouse) {
        JdbcCatalog c = new JdbcCatalog();
        Map<String, String> p = new HashMap<>();
        p.put("uri", url);
        p.put("warehouse", warehouse);
        p.put("io-impl", "org.apache.iceberg.inmemory.InMemoryFileIO");
        p.put("jdbc.user", user);
        p.put("jdbc.password", "");
        c.initialize("lake", p);
        return c;
    }

    public static TableIdentifier create(JdbcCatalog c, String name, int retries) {
        Namespace ns = Namespace.of("db");
        if (!c.namespaceExists(ns)) {
            c.createNamespace(ns);
        }
        TableIdentifier id = TableIdentifier.of(ns, name);
        c.createTable(id, SCHEMA, PartitionSpec.unpartitioned(), Map.of(
                TableProperties.COMMIT_NUM_RETRIES, Integer.toString(retries),
                TableProperties.COMMIT_MIN_RETRY_WAIT_MS, "1",
                TableProperties.COMMIT_MAX_RETRY_WAIT_MS, "20"));
        return id;
    }

    public static DataFile file(String path) {
        return DataFiles.builder(PartitionSpec.unpartitioned()).withPath("mem:/data/" + path + ".parquet")
                .withFileSizeInBytes(10).withRecordCount(1).build();
    }

    /** The data file paths the table currently holds. */
    public static List<String> files(Table t) {
        t.refresh();
        List<String> out = new ArrayList<>();
        try (CloseableIterable<FileScanTask> tasks = t.newScan().planFiles()) {
            tasks.forEach(f -> out.add(f.file().location().toString()));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return out;
    }
}
