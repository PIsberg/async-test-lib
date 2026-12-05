package com.example;

import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.Path;
import org.apache.hudi.client.HoodieJavaWriteClient;
import org.apache.hudi.client.WriteStatus;
import org.apache.hudi.client.common.HoodieJavaEngineContext;
import org.apache.hudi.client.transaction.lock.InProcessLockProvider;
import org.apache.hudi.common.engine.EngineType;
import org.apache.hudi.common.model.*;
import org.apache.hudi.common.table.HoodieTableMetaClient;
import org.apache.hudi.common.table.view.HoodieTableFileSystemView;
import org.apache.hudi.common.util.Option;
import org.apache.hudi.config.*;
import org.apache.hudi.index.HoodieIndex;
import org.apache.hudi.storage.hadoop.HadoopStorageConfiguration;
import org.apache.parquet.avro.AvroParquetReader;
import org.apache.parquet.hadoop.ParquetReader;
import org.apache.parquet.hadoop.util.HadoopInputFile;

/** A copy-on-write Hudi table of (id, v) in one partition on the local file system, written with the Java client. */
public final class Lake {
    static final String SCHEMA = "{\"type\":\"record\",\"name\":\"row\",\"fields\":[{\"name\":\"id\",\"type\":\"string\"},{\"name\":\"v\",\"type\":\"long\"}]}";
    static final Schema AVRO = new Schema.Parser().parse(SCHEMA);
    static final String PART = "p";

    public final String path;

    private Lake(String path) {
        this.path = path;
    }

    public static Lake create(String name) throws Exception {
        return create(name, HoodieTableType.COPY_ON_WRITE);
    }

    public static Lake create(String name, HoodieTableType type) throws Exception {
        String path = Files.createTempDirectory("hudi-" + name).toUri().toString();
        HoodieTableMetaClient.newTableBuilder().setTableType(type).setTableName("t")
                .setPayloadClassName(HoodieAvroPayload.class.getName()).initTable(conf(), path);
        return new Lake(path);
    }

    static HadoopStorageConfiguration conf() {
        return new HadoopStorageConfiguration(new Configuration());
    }

    /** One writer. With occ, optimistic concurrency control and the in-process lock, as the multi-writer guide asks. */
    public HoodieJavaWriteClient<HoodieAvroPayload> writer(boolean occ) {
        return writer(occ, b -> { });
    }

    public HoodieJavaWriteClient<HoodieAvroPayload> writer(boolean occ, java.util.function.Consumer<HoodieWriteConfig.Builder> more) {
        HoodieWriteConfig.Builder b = HoodieWriteConfig.newBuilder().withPath(path).withSchema(SCHEMA).forTable("t")
                .withEngineType(EngineType.JAVA)
                .withIndexConfig(HoodieIndexConfig.newBuilder().withIndexType(HoodieIndex.IndexType.BLOOM).build())
                .withEmbeddedTimelineServerEnabled(false);
        if (occ) {
            b.withWriteConcurrencyMode(WriteConcurrencyMode.OPTIMISTIC_CONCURRENCY_CONTROL)
                    .withLockConfig(HoodieLockConfig.newBuilder().withLockProvider(InProcessLockProvider.class).build())
                    .withCleanConfig(HoodieCleanConfig.newBuilder().withFailedWritesCleaningPolicy(HoodieFailedWritesCleaningPolicy.LAZY).build());
        }
        more.accept(b);
        return new HoodieJavaWriteClient<>(new HoodieJavaEngineContext(conf()), b.build());
    }

    /** "p3/..." lives in partition p3; every other key in partition p. */
    static String partition(String id) {
        return id.contains("/") ? id.substring(0, id.indexOf('/')) : PART;
    }

    static HoodieRecord<HoodieAvroPayload> record(String id, long v) {
        GenericRecord r = new GenericData.Record(AVRO);
        r.put("id", id);
        r.put("v", v);
        return new HoodieAvroRecord<>(new HoodieKey(id, partition(id)), new HoodieAvroPayload(Option.of(r)));
    }

    /** Upserts the keys with value v in one commit. Returns the instant; throws when the commit did not happen. */
    static String upsert(HoodieJavaWriteClient<HoodieAvroPayload> client, List<String> ids, long v) {
        return write(client, ids, v, false);
    }

    /** One commit of the keys with value v, by upsert or by plain insert. */
    static String write(HoodieJavaWriteClient<HoodieAvroPayload> client, List<String> ids, long v, boolean insert) {
        String instant = client.startCommit();
        List<HoodieRecord<HoodieAvroPayload>> records = new ArrayList<>();
        for (String id : ids) records.add(record(id, v));
        List<WriteStatus> statuses = insert ? client.insert(records, instant) : client.upsert(records, instant);
        for (WriteStatus s : statuses) {
            if (s.hasErrors()) throw new IllegalStateException("write errors: " + s.getErrors());
        }
        if (!client.commit(instant, statuses)) throw new IllegalStateException("commit returned false");
        return instant;
    }

    /** What a snapshot query sees: the latest base file of every file group among completed commits. */
    public Map<String, List<Long>> read(String... partitions) throws Exception {
        HoodieTableMetaClient meta = HoodieTableMetaClient.builder().setConf(conf()).setBasePath(path).build();
        Map<String, List<Long>> rows = new TreeMap<>();
        HoodieTableFileSystemView view = HoodieTableFileSystemView.fileListingBasedFileSystemView(new HoodieJavaEngineContext(conf()), meta,
                meta.getActiveTimeline().getCommitsTimeline().filterCompletedInstants());
        try {
            List<HoodieBaseFile> files = new ArrayList<>();
            for (String p : partitions.length == 0 ? new String[] {PART} : partitions) files.addAll(view.getLatestBaseFiles(p).toList());
            for (HoodieBaseFile f : files) {
                try (ParquetReader<GenericRecord> in = AvroParquetReader.<GenericRecord>builder(HadoopInputFile.fromPath(new Path(f.getPath()), new Configuration())).build()) {
                    for (GenericRecord r = in.read(); r != null; r = in.read()) {
                        rows.computeIfAbsent(r.get("id").toString(), k -> new ArrayList<>()).add((Long) r.get("v"));
                    }
                }
            }
        } finally {
            view.close();
        }
        return rows;
    }
}
