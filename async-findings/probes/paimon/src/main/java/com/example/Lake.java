package com.example;

import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.paimon.catalog.*;
import org.apache.paimon.data.GenericRow;
import org.apache.paimon.data.InternalRow;
import org.apache.paimon.fs.Path;
import org.apache.paimon.reader.RecordReader;
import org.apache.paimon.schema.Schema;
import org.apache.paimon.table.Table;
import org.apache.paimon.table.sink.*;
import org.apache.paimon.table.source.ReadBuilder;
import org.apache.paimon.types.DataTypes;

/** A Paimon filesystem catalog in a fresh local directory, and the few operations the repros need. */
public final class Lake {
    public final Catalog catalog;
    public final java.nio.file.Path dir;

    private Lake() throws Exception {
        dir = Files.createTempDirectory("paimon");
        catalog = CatalogFactory.createCatalog(CatalogContext.create(new Path(dir.toUri())));
        catalog.createDatabase("db", true);
    }

    public static Lake create() throws Exception {
        return new Lake();
    }

    public static Identifier id(String name) {
        return Identifier.create("db", name);
    }

    /** (k INT, v BIGINT); with a primary key on k when buckets is positive. Options come as name, value pairs. */
    public Table table(String name, int buckets, String... options) throws Exception {
        Schema.Builder s = Schema.newBuilder().column("k", DataTypes.INT()).column("v", DataTypes.BIGINT());
        if (buckets > 0) {
            s.primaryKey("k").option("bucket", Integer.toString(buckets));
        }
        for (int i = 0; i < options.length; i += 2) s.option(options[i], options[i + 1]);
        catalog.createTable(id(name), s.build(), false);
        return catalog.getTable(id(name));
    }

    /** Sum of v and number of rows, from a fresh table object. */
    public long[] read(String name) throws Exception {
        Table t = catalog.getTable(id(name));
        ReadBuilder b = t.newReadBuilder();
        long[] total = new long[2];
        try (RecordReader<InternalRow> r = b.newRead().createReader(b.newScan().plan())) {
            r.forEachRemaining(row -> {
                total[0] += row.getLong(1);
                total[1]++;
            });
        }
        return total;
    }

    static GenericRow row(int k, long v) {
        return GenericRow.of(k, v);
    }
}
