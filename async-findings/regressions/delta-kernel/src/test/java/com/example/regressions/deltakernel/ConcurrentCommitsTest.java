package com.example.regressions.deltakernel;

// caught-by #1909: INVARIANT

import io.delta.kernel.engine.Engine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.deltakernel.Runs.causeChain;
import static com.example.regressions.deltakernel.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Delta Kernel 4.4.1 ({@code delta-kernel-defaults} with {@code delta-storage} 4.4.1): concurrent
 * blind appends to one table on the local filesystem lose commits that {@code commit()} reported
 * successful, or leave the log unreadable with a {@code ChecksumException} (async-findings report
 * 76, #1909). {@code HDFSLogStore.write} takes its lock only when the filesystem is a
 * {@code RawLocalFileSystem}; a {@code file:} path with a default Hadoop configuration resolves to
 * {@code LocalFileSystem}, which wraps one and is not one, so two writers of the same log version
 * can both pass the existence check and both rename, data file and {@code .crc} sidecar in two steps.
 * Delta documents the local filesystem as possibly unsafe for concurrent writers; the report covers
 * how it fails. The report saw 8 writers leave the table unreadable in 12 of 12 cases.
 *
 * <p>Invariant: every append whose {@code commit()} returned a version is in the table read back
 * afterwards. Each round creates a table under {@code target/}, and 4 workers make 10 appends each
 * of 50 data files; before every commit the workers line up, so they all try the same next version.
 * The defect shows as a version reported to two appends with one of them missing, or as a log no
 * reader can open; both break the invariant, and the assertion names which one the round saw.
 *
 * <p>The twin runs the same workload with every {@code commit()} under one lock in the application,
 * one writer at a time, as Delta's storage page implies for this filesystem, and checks that all 40 appends
 * of each of its 4 rounds committed, none failed, and every one is in the table.
 *
 * <p>Linux only: on Windows, Hadoop's local filesystem cannot create the table at all without
 * {@code winutils} ("HADOOP_HOME and hadoop.home.dir are unset", seen on this build), so neither
 * test can run there. The tables are local files and no remote storage is configured.
 */
class ConcurrentCommitsTest {

    private static final int WRITERS = 4;
    private static final int APPENDS = 10;
    private static final int FILES = 50;

    private record Totals(AtomicInteger committed, AtomicInteger failed) {
    }

    private Totals run(int rounds, boolean serialized) throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        Map<Integer, String> tables = new ConcurrentHashMap<>();
        Map<Integer, Map<Long, List<String>>> versions = new ConcurrentHashMap<>();
        Map<Integer, Map<String, Integer>> failures = new ConcurrentHashMap<>();
        Totals totals = new Totals(new AtomicInteger(), new AtomicInteger());
        Object commitLock = new Object();
        Engine engine = DeltaTables.engine();
        AsyncTestRunner.run(config(WRITERS, rounds).build(), () -> {
            int body = bodies.getAndIncrement();
            int round = body / WRITERS;
            String path = tables.computeIfAbsent(round, r -> {
                try {
                    return DeltaTables.create("round-" + r + "-");
                } catch (Exception e) {
                    throw new IllegalStateException("could not create the table", e);
                }
            });
            Map<Long, List<String>> reported = versions.computeIfAbsent(round, r -> new ConcurrentHashMap<>());
            Map<String, Integer> failed = failures.computeIfAbsent(round, r -> new ConcurrentHashMap<>());
            for (int i = 0; i < APPENDS; i++) {
                String file = "part-" + body + "-" + i;
                DeltaTables.Pending append = null;
                try {
                    append = DeltaTables.prepare(engine, path, file, FILES);
                } catch (Exception e) {
                    failed.merge(rootName(e), 1, Integer::sum);
                }
                // Every worker lines up here on every append, failed or not, so the counts stay even.
                AsyncTestContext.rendezvous();
                if (append == null) {
                    continue;
                }
                try {
                    long version;
                    if (serialized) {
                        synchronized (commitLock) {
                            version = append.commit();
                        }
                    } else {
                        version = append.commit();
                    }
                    reported.computeIfAbsent(version, v -> new CopyOnWriteArrayList<>()).add(file);
                    totals.committed().incrementAndGet();
                } catch (Exception e) {
                    failed.merge(rootName(e), 1, Integer::sum);
                }
            }
            AsyncTestContext.rendezvous();
            if (body % WRITERS == 0) {
                failed.values().forEach(totals.failed()::addAndGet);
                checkEveryReportedCommitIsInTheTable(round, path, reported, failed);
            }
        });
        return totals;
    }

    private static void checkEveryReportedCommitIsInTheTable(int round, String path, Map<Long, List<String>> reported,
                                                             Map<String, Integer> failed) {
        long count = reported.values().stream().mapToLong(List::size).sum();
        Set<String> files;
        try {
            files = DeltaTables.files(path);
        } catch (Exception e) {
            throw new AssertionError("round " + round + ": appends that commit() reported are not in the table: all " + count
                    + ", reading it throws " + rootName(e) + "; failed appends " + failed, e);
        }
        List<String> missing = reported.values().stream().flatMap(List::stream)
                .filter(file -> !files.contains(file + "-0.parquet")).toList();
        if (!missing.isEmpty()) {
            List<Long> shared = reported.entrySet().stream().filter(e -> e.getValue().size() > 1).map(Map.Entry::getKey).sorted().toList();
            throw new AssertionError("round " + round + ": appends that commit() reported are not in the table: " + missing.size()
                    + " of " + count + ", " + missing + "; versions reported to more than one append " + shared
                    + "; failed appends " + failed);
        }
    }

    private static String rootName(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        return root == e ? e.getClass().getSimpleName() : e.getClass().getSimpleName() + " caused by " + root.getClass().getSimpleName();
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void concurrentCommitsOnTheLocalFilesystemLoseReportedCommits() {
        // 60 rounds is a cap: the runner stops at the first broken round. Pinned to 4 cores under WSL a
        // round took about 1 s and 2 to 3 rounds in 12 broke, so the cap is far beyond what a run needs.
        Throwable thrown = assertThrows(Throwable.class, () -> run(60, false));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("appends that commit() reported are not in the table"), chain);
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void commitsSerializedByTheApplicationAreAllInTheTable() throws Throwable {
        int rounds = 4;
        Totals totals = run(rounds, true);
        assertEquals(rounds * WRITERS * APPENDS, totals.committed().get(), "every append committed");
        assertEquals(0, totals.failed().get(), "no append failed");
    }
}
