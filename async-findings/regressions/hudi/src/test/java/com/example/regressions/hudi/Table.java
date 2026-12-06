package com.example.regressions.hudi;

import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.hadoop.conf.Configuration;
import org.apache.hudi.client.HoodieJavaWriteClient;
import org.apache.hudi.client.WriteStatus;
import org.apache.hudi.client.common.HoodieJavaEngineContext;
import org.apache.hudi.client.transaction.lock.InProcessLockProvider;
import org.apache.hudi.common.engine.EngineType;
import org.apache.hudi.common.model.HoodieAvroPayload;
import org.apache.hudi.common.model.HoodieAvroRecord;
import org.apache.hudi.common.model.HoodieBaseFile;
import org.apache.hudi.common.model.HoodieFailedWritesCleaningPolicy;
import org.apache.hudi.common.model.HoodieKey;
import org.apache.hudi.common.model.HoodieRecord;
import org.apache.hudi.common.model.HoodieTableType;
import org.apache.hudi.common.model.WriteConcurrencyMode;
import org.apache.hudi.common.table.HoodieTableMetaClient;
import org.apache.hudi.common.table.view.HoodieTableFileSystemView;
import org.apache.hudi.common.util.Option;
import org.apache.hudi.config.HoodieArchivalConfig;
import org.apache.hudi.config.HoodieCleanConfig;
import org.apache.hudi.config.HoodieIndexConfig;
import org.apache.hudi.config.HoodieLockConfig;
import org.apache.hudi.config.HoodieWriteConfig;
import org.apache.hudi.index.HoodieIndex;
import org.apache.hudi.storage.hadoop.HadoopStorageConfiguration;
import org.apache.parquet.avro.AvroParquetReader;
import org.apache.parquet.hadoop.ParquetReader;
import org.apache.parquet.hadoop.util.HadoopInputFile;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * A copy-on-write Hudi table of (id, v) on the local file system, written with the Java client, as
 * the probe of report 83 sets it up: optimistic concurrency control with the in-process lock
 * provider and lazy cleaning of failed writes, which the multi-writer guide asks for. Writer
 * {@code w} writes only partition {@code p<w>}, so no two writers ever touch the same file group.
 * The table lives under {@code target/}, not a JUnit {@code @TempDir}.
 */
final class Table {

    private static final String SCHEMA = "{\"type\":\"record\",\"name\":\"row\",\"fields\":["
            + "{\"name\":\"id\",\"type\":\"string\"},{\"name\":\"v\",\"type\":\"long\"}]}";
    private static final Schema AVRO = new Schema.Parser().parse(SCHEMA);

    private final String path;
    private final int writers;
    private final boolean ignorePostCommitFailures;

    private Table(String path, int writers, boolean ignorePostCommitFailures) {
        this.path = path;
        this.writers = writers;
        this.ignorePostCommitFailures = ignorePostCommitFailures;
    }

    /** A new table under {@code dir}, with one committed seed row per partition. */
    static Table create(Path dir, int writers, boolean ignorePostCommitFailures) throws Exception {
        String path = dir.toAbsolutePath().toUri().toString();
        HoodieTableMetaClient.newTableBuilder().setTableType(HoodieTableType.COPY_ON_WRITE).setTableName("t")
                .setPayloadClassName(HoodieAvroPayload.class.getName()).initTable(conf(), path);
        Table table = new Table(path, writers, ignorePostCommitFailures);
        List<String> seeds = new ArrayList<>();
        for (int w = 0; w < writers; w++) {
            seeds.add("p" + w + "/seed");
        }
        try (HoodieJavaWriteClient<HoodieAvroPayload> client = table.writer()) {
            table.insert(client, seeds); // also creates the metadata table before the writers start
        }
        return table;
    }

    private static HadoopStorageConfiguration conf() {
        return new HadoopStorageConfiguration(new Configuration());
    }

    /**
     * One writer, as one job would open it. Cleaning keeps 2 commits and archiving 4 to 5, so a
     * clean is pending after the first few commits; every other option is Hudi's default.
     */
    HoodieJavaWriteClient<HoodieAvroPayload> writer() {
        HoodieWriteConfig config = HoodieWriteConfig.newBuilder().withPath(path).withSchema(SCHEMA).forTable("t")
                .withEngineType(EngineType.JAVA)
                .withIndexConfig(HoodieIndexConfig.newBuilder().withIndexType(HoodieIndex.IndexType.BLOOM).build())
                .withEmbeddedTimelineServerEnabled(false)
                .withWriteConcurrencyMode(WriteConcurrencyMode.OPTIMISTIC_CONCURRENCY_CONTROL)
                .withLockConfig(HoodieLockConfig.newBuilder().withLockProvider(InProcessLockProvider.class).build())
                .withCleanConfig(HoodieCleanConfig.newBuilder().retainCommits(2)
                        .withFailedWritesCleaningPolicy(HoodieFailedWritesCleaningPolicy.LAZY).build())
                .withArchivalConfig(HoodieArchivalConfig.newBuilder().archiveCommitsWith(4, 5).build())
                .withCanIgnorePostCommitFailures(ignorePostCommitFailures)
                .build();
        return new HoodieJavaWriteClient<>(new HoodieJavaEngineContext(conf()), config);
    }

    /** Inserts the keys in one commit; throws when the write or the commit fails. */
    void insert(HoodieJavaWriteClient<HoodieAvroPayload> client, List<String> ids) {
        String instant = client.startCommit();
        List<HoodieRecord<HoodieAvroPayload>> records = new ArrayList<>();
        for (String id : ids) {
            GenericRecord r = new GenericData.Record(AVRO);
            r.put("id", id);
            r.put("v", 1L);
            records.add(new HoodieAvroRecord<>(new HoodieKey(id, id.substring(0, id.indexOf('/'))),
                    new HoodieAvroPayload(Option.of(r))));
        }
        List<WriteStatus> statuses = client.insert(records, instant);
        for (WriteStatus s : statuses) {
            if (s.hasErrors()) {
                throw new IllegalStateException("write errors: " + s.getErrors());
            }
        }
        if (!client.commit(instant, statuses)) {
            throw new IllegalStateException("commit returned false");
        }
    }

    /** What a snapshot query counts: the rows of the latest base file of every file group, over completed commits. */
    int rows() throws Exception {
        HoodieTableMetaClient meta = HoodieTableMetaClient.builder().setConf(conf()).setBasePath(path).build();
        HoodieTableFileSystemView view = HoodieTableFileSystemView.fileListingBasedFileSystemView(
                new HoodieJavaEngineContext(conf()), meta,
                meta.getActiveTimeline().getCommitsTimeline().filterCompletedInstants());
        int rows = 0;
        try {
            for (int w = 0; w < writers; w++) {
                for (HoodieBaseFile f : view.getLatestBaseFiles("p" + w).toList()) {
                    try (ParquetReader<GenericRecord> in = AvroParquetReader.<GenericRecord>builder(
                            HadoopInputFile.fromPath(new org.apache.hadoop.fs.Path(f.getPath()), new Configuration())).build()) {
                        for (GenericRecord r = in.read(); r != null; r = in.read()) {
                            rows++;
                        }
                    }
                }
            }
        } finally {
            view.close();
        }
        return rows;
    }
}
