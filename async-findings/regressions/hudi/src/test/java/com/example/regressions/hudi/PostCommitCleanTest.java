package com.example.regressions.hudi;

// caught-by #1920: INVARIANT

import org.apache.hudi.client.HoodieJavaWriteClient;
import org.apache.hudi.common.model.HoodieAvroPayload;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.hudi.Runs.causeChain;
import static com.example.regressions.hudi.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache Hudi 1.2.1 (Java write client): with several writers, {@code commit()} throws after the
 * data is committed, so the job an application reruns inserts the rows a second time
 * (async-findings report 83, #1920; upstream apache/hudi#16187, closed as fixed, still reproduces).
 * {@code BaseHoodieWriteClient.commitStats} completes the instant, then runs the post-commit clean
 * inside {@code commit()}. Two writers that pick up the same pending clean both move it from
 * requested to inflight outside the transaction lock; the loser fails on the existing
 * {@code .clean.inflight} file, and {@code CleanActionExecutor.checkIfOtherWriterCommitted} forgives
 * it only once the winner has completed the clean. Unless
 * {@code hoodie.write.can.ignore.post.commit.failures} is set (default {@code false}), that failure
 * is rethrown from {@code commit()}.
 *
 * <p>Each round, 4 writers with a partition each (no two ever touch one file group) insert 2 new
 * keys, each in a job of its own, and a job that throws is run again, as a failed job would be. The
 * invariant, checked after every round: the table holds exactly one row per key written. The report
 * saw 602 rows for 328 keys with 8 writers, and here round 1 or 2 already fails on a 4-core
 * Linux machine; the runner stops at the first failing round, so the 30-round cap costs time only
 * when the defect does not show. The twin runs the same 15 rounds of jobs with
 * {@code hoodie.write.can.ignore.post.commit.failures=true}, the opt-in Hudi added for failures
 * after the commit (apache/hudi#18196): no committed job is reported as failed, and every round
 * must hold one row per key.
 *
 * <p>Both tests run on Linux only, a real platform requirement: Hudi writes through Hadoop's local
 * file system, which on Windows needs {@code winutils.exe} and {@code HADOOP_HOME}; without them
 * creating the table already throws {@code FileNotFoundException: HADOOP_HOME and hadoop.home.dir
 * are unset}, so neither test could reach the defect. The report ran on Linux, as CI does.
 */
class PostCommitCleanTest {

    private static final int WRITERS = 4;
    private static final int ATTEMPTS = 5;

    /** Not a {@code @TempDir}: Hudi and Hadoop may keep files open after a failed round. */
    private final Path dir = Path.of("target", "post-commit-clean", Long.toString(System.nanoTime()));

    /** Runs the jobs; returns the number of keys written, seeds included. */
    private int run(boolean ignorePostCommitFailures, int rounds) throws Throwable {
        Table table = Table.create(dir, WRITERS, ignorePostCommitFailures);
        Set<String> keys = ConcurrentHashMap.newKeySet();
        for (int w = 0; w < WRITERS; w++) {
            keys.add("p" + w + "/seed");
        }
        AtomicInteger bodies = new AtomicInteger();
        Map<Integer, Queue<Throwable>> thrown = new ConcurrentHashMap<>();
        AsyncTestRunner.run(config(WRITERS, rounds).build(), () -> {
            int body = bodies.getAndIncrement();
            int round = body / WRITERS;
            int w = body % WRITERS; // rounds run one after another, so each round has writers 0 to 3
            List<String> ids = List.of("p" + w + "/r" + round + "-a", "p" + w + "/r" + round + "-b");
            AsyncTestContext.rendezvous(); // the writers of the round start their jobs together
            for (int attempt = 1; ; attempt++) {
                try (HoodieJavaWriteClient<HoodieAvroPayload> client = table.writer()) {
                    table.insert(client, ids);
                    break;
                } catch (RuntimeException e) {
                    thrown.computeIfAbsent(round, r -> new ConcurrentLinkedQueue<>()).add(e);
                    if (attempt == ATTEMPTS) {
                        throw e;
                    }
                }
            }
            keys.addAll(ids);
            AsyncTestContext.rendezvous(); // every job of the round has returned
            if (w == 0) {
                int rows = table.rows();
                if (rows != keys.size()) {
                    Queue<Throwable> failures = thrown.getOrDefault(round, new ConcurrentLinkedQueue<>());
                    String why = rows > keys.size() && !failures.isEmpty()
                            ? "; a commit() threw after its rows were committed, and the rerun inserted them again"
                            : "";
                    AssertionError broken = new AssertionError("round " + round + ": the table holds " + rows
                            + " rows for " + keys.size() + " keys" + why, failures.peek());
                    failures.stream().skip(1).forEach(broken::addSuppressed); // every job of the round that threw
                    throw broken;
                }
            }
        });
        return keys.size();
    }

    @Test
    @EnabledOnOs(value = OS.LINUX, disabledReason = "Hadoop's local file system needs winutils.exe on Windows,"
            + " which is not on Maven Central; without it no table can be created")
    void aCommitThatThrowsAfterCommittingMakesTheRerunDuplicateRows() {
        Throwable thrown = assertThrows(AssertionError.class, () -> run(false, 30));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("rows were committed, and the rerun inserted them again"), chain);
        // one of the report's two routes from the post-commit clean: the loser of the race on a
        // pending clean, or a rollback of it that cannot delete its instant
        assertTrue(chain.contains(".clean.inflight") && chain.contains("FileAlreadyExistsException")
                || chain.contains("Could not delete instant"), chain);
    }

    @Test
    @EnabledOnOs(value = OS.LINUX, disabledReason = "Hadoop's local file system needs winutils.exe on Windows,"
            + " which is not on Maven Central; without it no table can be created")
    void ignoringPostCommitFailuresKeepsOneRowPerKey() throws Throwable {
        int rounds = 15;
        assertEquals(WRITERS + 2 * WRITERS * rounds, run(true, rounds));
    }
}
