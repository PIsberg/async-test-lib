package com.example;

import static com.example.Lake.row;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.paimon.table.Table;
import org.apache.paimon.table.sink.*;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import se.deversity.asynctest.AsyncTest;

/** Eight threads committing to tables with a sum aggregation, every compaction option but the engine at its default. */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PaimonProbeTest {
    static final String[] SUM = {"merge-engine", "aggregation", "fields.v.aggregate-function", "sum"};
    static Lake lake;
    static final AtomicLong batch = new AtomicLong();
    static final AtomicLong streamed = new AtomicLong();
    static final AtomicInteger batchThrew = new AtomicInteger();
    static final AtomicInteger streamThrew = new AtomicInteger();
    static final AtomicInteger users = new AtomicInteger();
    static final AtomicLong identifiers = new AtomicLong();
    static final ThreadLocal<String> user = ThreadLocal.withInitial(() -> "w" + users.getAndIncrement());

    @BeforeAll
    static void start() throws Exception {
        lake = Lake.create();
        lake.table("batch", 1, SUM);
        lake.table("stream", 1, SUM);
    }

    /** Control: the streaming API, recovering from a commit that threw with filterAndCommit. */
    @Order(1)
    @AsyncTest(threads = 8, invocations = 10, timeoutMs = 600_000)
    void streamingCommit() throws Exception {
        long id = identifiers.getAndIncrement();
        StreamWriteBuilder b = lake.catalog.getTable(Lake.id("stream")).newStreamWriteBuilder().withCommitUser(user.get() + "-" + id);
        try (StreamTableWrite write = b.newWrite(); StreamTableCommit commit = b.newCommit()) {
            for (int i = 0; i < 10; i++) write.write(row(i, 1));
            List<CommitMessage> messages = write.prepareCommit(false, id);
            try {
                commit.commit(id, messages);
            } catch (RuntimeException e) {
                streamThrew.incrementAndGet();
                try (StreamTableCommit again = b.newCommit()) {
                    again.filterAndCommit(Map.of(id, messages));
                }
            }
        }
        streamed.addAndGet(10);
    }

    @Order(2)
    @Test
    void everyStreamingCommitIsThereOnce() throws Exception {
        long sum = lake.read("stream")[0];
        System.out.println("RESULT stream: expected=" + streamed + " sum=" + sum + " commits that threw=" + streamThrew);
        assertEquals(streamed.get(), sum);
    }

    /** One batch job per execution, run again while its commit throws. */
    @Order(3)
    @AsyncTest(threads = 8, invocations = 10, timeoutMs = 600_000)
    void batchJob() throws Exception {
        for (int attempt = 0; attempt < 50; attempt++) {
            try (Retry.Job job = new Retry.Job(lake, "batch", 0)) {
                job.commit.commit(job.messages);
                batch.addAndGet(10);
                return;
            } catch (RuntimeException e) {
                batchThrew.incrementAndGet();
            }
        }
        throw new IllegalStateException("never committed");
    }

    @Order(4)
    @Test
    void everyBatchJobIsThereOnce() throws Exception {
        long sum = lake.read("batch")[0];
        System.out.println("RESULT batch: expected=" + batch + " sum=" + sum + " commits that threw=" + batchThrew);
        assertEquals(batch.get(), sum);
    }
}
