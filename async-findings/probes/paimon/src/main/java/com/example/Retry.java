package com.example;

import static com.example.Lake.row;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.paimon.Snapshot;
import org.apache.paimon.table.FileStoreTable;
import org.apache.paimon.table.Table;
import org.apache.paimon.table.sink.*;

/** No async-test-lib: a batch commit that throws is retried. Does the table then hold the job's rows once? */
public final class Retry {
    static Lake lake;
    static final String[] SUM = {"merge-engine", "aggregation", "fields.v.aggregate-function", "sum", "num-sorted-run.compaction-trigger", "2"};

    public static void main(String[] args) throws Exception {
        lake = Lake.create();
        Plain.report("twoJobs-sum", n -> twoJobs(n, 1, 1, SUM));
        Plain.report("twoJobs-bucketedAppend", n -> twoJobs(n, 1, 0, "bucket", "1", "bucket-key", "k", "compaction.min.file-num", "2"));
        // no compaction option set: after how many earlier jobs does a default table do it?
        for (int seed = 1; seed <= 6; seed++) {
            int s = seed;
            Plain.report("defaults-sum-after" + s, n -> twoJobs(n, s, 1, "merge-engine", "aggregation", "fields.v.aggregate-function", "sum"));
            Plain.report("defaults-bucketedAppend-after" + s, n -> twoJobs(n, s, 0, "bucket", "1", "bucket-key", "k"));
        }
        Plain.report("streamRecover-sum", Retry::stream);
        for (int run = 0; run < Integer.getInteger("runs", 3); run++) {
            Plain.report("concurrentJobs-sum" + run, n -> concurrent(n, 1, SUM));
            Plain.report("concurrentJobs-bucketedAppend" + run, n -> concurrent(n, 0, "bucket", "1", "bucket-key", "k", "compaction.min.file-num", "2"));
        }
        System.exit(0);
    }

    /** One batch job: ten rows of value 1, in one commit. */
    static final class Job implements AutoCloseable {
        final BatchTableWrite write;
        final BatchTableCommit commit;
        final List<CommitMessage> messages;

        Job(String name, int keyOffset) throws Exception {
            this(Retry.lake, name, keyOffset);
        }

        Job(Lake in, String name, int keyOffset) throws Exception {
            BatchWriteBuilder b = in.catalog.getTable(Lake.id(name)).newBatchWriteBuilder();
            write = b.newWrite();
            commit = b.newCommit();
            for (int i = 0; i < 10; i++) write.write(row(keyOffset + i, 1));
            messages = write.prepareCommit();
        }

        @Override
        public void close() throws Exception {
            write.close();
            commit.close();
        }
    }

    static String snapshots(String name, long after) throws Exception {
        FileStoreTable t = (FileStoreTable) lake.catalog.getTable(Lake.id(name));
        StringBuilder s = new StringBuilder();
        for (long i = after + 1; i <= t.snapshotManager().latestSnapshotId(); i++) s.append(t.snapshotManager().snapshot(i).commitKind()).append(' ');
        return s.toString().trim();
    }

    static long latest(String name) throws Exception {
        Long id = ((FileStoreTable) lake.catalog.getTable(Lake.id(name))).snapshotManager().latestSnapshotId();
        return id == null ? 0 : id;
    }

    /** Single threaded: two jobs prepare against the same files, then commit one after the other. */
    static String twoJobs(String name, int seed, int pk, String... options) throws Exception {
        lake.table(name, pk, options);
        // earlier jobs, so that the bucket holds files to compact
        for (int j = 0; j < seed; j++) {
            try (Job job = new Job(name, 0)) {
                job.commit.commit(job.messages);
            }
        }
        String out;
        try (Job a = new Job(name, 0); Job b = new Job(name, 0)) {
            long before = lake.read(name)[0];
            a.commit.commit(a.messages);
            long between = latest(name);
            String thrown = "nothing";
            try {
                b.commit.commit(b.messages);
            } catch (RuntimeException e) {
                thrown = Plain.brief(e).substring(0, 60);
            }
            long after = lake.read(name)[0];
            out = "sum before=" + before + " after A and B=" + after + " (each adds 10) B threw: " + thrown + " ; snapshots B made: [" + snapshots(name, between) + "]";
            if (!thrown.equals("nothing")) {
                try (Job again = new Job(name, 0)) {
                    again.commit.commit(again.messages);
                    out += " ; B run again, sum=" + lake.read(name)[0] + " for " + (before + 20) + " expected";
                } catch (RuntimeException e) {
                    out += " ; B run again threw too, sum=" + lake.read(name)[0];
                }
            }
        }
        return out;
    }

    /** The streaming API with the same two committers: recovery with filterAndCommit after the commit threw. */
    static String stream(String name) throws Exception {
        Table table = lake.table(name, 1, SUM);
        AtomicLong expected = new AtomicLong();
        AtomicInteger thrown = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<?>> fs = new ArrayList<>();
        for (int w = 0; w < 8; w++) {
            String user = "stream-" + w;
            fs.add(pool.submit(() -> {
                StreamWriteBuilder b = lake.catalog.getTable(Lake.id(name)).newStreamWriteBuilder().withCommitUser(user);
                StreamTableWrite write = b.newWrite();
                for (long c = 0; c < 10; c++) {
                    for (int i = 0; i < 10; i++) write.write(row(i, 1));
                    List<CommitMessage> messages = write.prepareCommit(false, c);
                    try (StreamTableCommit commit = b.newCommit()) {
                        commit.commit(c, messages);
                    } catch (RuntimeException e) {
                        thrown.incrementAndGet();
                        try (StreamTableCommit again = b.newCommit()) {
                            again.filterAndCommit(Map.of(c, messages));
                        }
                        write.close();
                        write = b.newWrite();
                    }
                    expected.addAndGet(10);
                }
                write.close();
                return null;
            }));
        }
        for (Future<?> f : fs) f.get();
        pool.shutdown();
        return "commits=80 that threw=" + thrown + " recovered with filterAndCommit, expected sum=" + expected + " sum=" + lake.read(name)[0];
    }

    /** Eight threads run batch jobs; a job whose commit throws is run again until a commit returns. */
    static String concurrent(String name, int pk, String... options) throws Exception {
        lake.table(name, pk, options);
        AtomicLong jobs = new AtomicLong();
        AtomicInteger thrown = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<?>> fs = new ArrayList<>();
        for (int w = 0; w < 8; w++) {
            int t = w;
            fs.add(pool.submit(() -> {
                for (int c = 0; c < 10; c++) {
                    boolean done = false;
                    for (int attempt = 0; attempt < 50 && !done; attempt++) {
                        try (Job job = new Job(name, pk > 0 ? 0 : t * 1000 + c * 10)) {
                            job.commit.commit(job.messages);
                            done = true;
                            jobs.incrementAndGet();
                        } catch (RuntimeException e) {
                            thrown.incrementAndGet();
                        }
                    }
                }
                return null;
            }));
        }
        for (Future<?> f : fs) f.get();
        pool.shutdown();
        long[] got = lake.read(name);
        return "jobs=" + jobs + " commits that threw=" + thrown + " expected sum=" + jobs.get() * 10 + " sum=" + got[0] + " rows=" + got[1];
    }
}
