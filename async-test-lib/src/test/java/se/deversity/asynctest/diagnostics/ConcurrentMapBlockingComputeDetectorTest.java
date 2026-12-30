package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.lang.management.ManagementFactory;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A function that waits while a ConcurrentHashMap holds a bin locked for it, and the calls that keep nobody out (#2325). */
class ConcurrentMapBlockingComputeDetectorTest {

    private final ConcurrentMapBlockingComputeDetector detector = new ConcurrentMapBlockingComputeDetector();
    private final ConcurrentHashMap<String, Integer> cache = new ConcurrentHashMap<>();

    private List<Violation> findings() {
        return detector.analyze().structuredViolations;
    }

    private static void onAnotherThread(Runnable work) throws InterruptedException {
        Thread other = new Thread(work);
        other.start();
        other.join();
    }

    /** A second thread that computes on {@code map}, which is what makes a wait on it someone else's problem. */
    private void sharedWithAnotherThread(Map<?, ?> map) throws InterruptedException {
        onAnotherThread(() -> detector.recordCompute(map));
    }

    private int load(Map<?, ?> map, String operation) {
        detector.recordBlockingCall(map, operation);
        return 1;
    }

    @Test
    void aWaitInsideComputeIfAbsentIsReported() throws InterruptedException {
        sharedWithAnotherThread(cache);
        cache.computeIfAbsent("a", key -> load(cache, "HttpClient.send"));

        assertEquals(1, findings().size(), findings()::toString);
        Violation v = findings().get(0);
        assertEquals(IssueSeverity.HIGH, v.severity());
        assertEquals("HttpClient.send", v.attributes().get("operation"));
        assertEquals("computeIfAbsent", v.attributes().get("method"));
        assertEquals(1L, v.attributes().get("calls"));
        assertEquals(2, v.attributes().get("threads"));
        assertTrue(String.valueOf(v.attributes().get("location")).contains("ConcurrentMapBlockingComputeDetectorTest"),
                v::toString);
        assertTrue(detector.analyze().toString().contains("CompletableFuture"), "the report names the fix");
    }

    @Test
    void everyMethodThatRunsItsFunctionUnderTheBinCounts() throws InterruptedException {
        sharedWithAnotherThread(cache);
        cache.put("a", 1);
        cache.compute("a", (key, old) -> load(cache, "Thread.sleep"));
        cache.computeIfPresent("a", (key, old) -> load(cache, "Thread.sleep"));
        cache.merge("a", 1, (old, more) -> load(cache, "Thread.sleep"));

        assertEquals(List.of("compute", "computeIfPresent", "merge"),
                findings().stream().map(v -> v.attributes().get("method")).sorted().toList());
    }

    /** Runs {@code function} in a watched {@code compute} of {@link #cache}, as a woven call site does. */
    private void computeWatched(Runnable function) {
        var watched = detector.computing(cache);
        try {
            cache.compute("a", (key, old) -> {
                function.run();
                return 1;
            });
        } finally {
            watched.end();
        }
    }

    private static boolean isBlockedOn(Object monitor, Thread thread) {
        var info = ManagementFactory.getThreadMXBean().getThreadInfo(thread.threadId());
        return info != null && info.getThreadState() == Thread.State.BLOCKED && info.getLockInfo() != null
                && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(monitor);
    }

    @Test
    void aWaitToEnterASynchronizedBlockIsReported() throws InterruptedException {
        sharedWithAnotherThread(cache);
        Object monitor = new Object();
        Thread computing = new Thread(() -> computeWatched(() -> ConcurrentMapBlockingComputeDetector.wovenMonitorEnter(monitor)));
        synchronized (monitor) {
            computing.start();
            for (int i = 0; i < 1_000 && !isBlockedOn(monitor, computing); i++) {
                Thread.sleep(10);
            }
            assertTrue(isBlockedOn(monitor, computing), "premise: the function waits for the monitor held here");
        }
        computing.join();

        assertEquals(1, findings().size(), findings()::toString);
        assertEquals("synchronized (held by another thread)", findings().get(0).attributes().get("operation"));
        assertEquals("compute", findings().get(0).attributes().get("method"));
    }

    private static final class Table {
        synchronized void audit() {
            // entering is the whole wait
        }

        static synchronized void auditAll() {
            // the same, for the monitor of the class
        }

        void read() {
            // takes no monitor
        }

        void readUnder(Object other) {
            synchronized (other) { // not the monitor of this table
                read();
            }
        }
    }

    /**
     * Lets {@code function} run in a watched {@code compute} on {@code computing} until it is blocked, while this thread holds
     * {@code held}, then runs {@code whileBlocked} here and lets go.
     */
    private void blockedInCompute(Thread.Builder computing, Object held, Runnable function, Runnable whileBlocked)
            throws InterruptedException {
        sharedWithAnotherThread(cache);
        Thread thread;
        synchronized (held) {
            thread = computing.start(() -> computeWatched(function));
            for (int i = 0; i < 1_000 && thread.getState() != Thread.State.BLOCKED; i++) {
                Thread.sleep(10);
            }
            assertEquals(Thread.State.BLOCKED, thread.getState(), "premise: the function waits for the monitor held here");
            whileBlocked.run();
        }
        thread.join();
    }

    /** #2353: the JVM counts no blocks of a virtual thread, so the thread that holds the monitor finds the wait. */
    @Test
    void aVirtualThreadsWaitToEnterABlockIsReportedOnce() throws InterruptedException {
        Object monitor = new Object();
        blockedInCompute(Thread.ofVirtual(), monitor, () -> {
            ConcurrentMapBlockingComputeDetector.wovenMonitorEnter(monitor);
            synchronized (monitor) {
                ConcurrentMapBlockingComputeDetector.wovenMonitorReleasing(monitor);
            }
        }, () -> {
            ConcurrentMapBlockingComputeDetector.wovenMonitorReleasing(monitor); // an inner block of this thread's
            ConcurrentMapBlockingComputeDetector.wovenMonitorReleasing(monitor);
        });

        assertEquals(1, findings().size(), findings()::toString);
        var attributes = findings().get(0).attributes();
        assertEquals("synchronized (held by another thread)", attributes.get("operation"));
        assertEquals("compute", attributes.get("method"));
        assertEquals(1L, attributes.get("calls"));
        assertTrue(String.valueOf(attributes.get("location")).contains("ConcurrentMapBlockingComputeDetectorTest"),
                attributes::toString);
    }

    /** #2353: such a method takes its monitor before any of its instructions, so its caller announces nothing. */
    @Test
    void aWaitToEnterASynchronizedMethodIsReported() throws InterruptedException {
        Table table = new Table();
        for (Thread.Builder kind : List.of(Thread.ofVirtual(), Thread.ofPlatform())) {
            blockedInCompute(kind, table, table::audit,
                    () -> ConcurrentMapBlockingComputeDetector.wovenMonitorReleasing(table));
        }
        blockedInCompute(Thread.ofVirtual(), Table.class, Table::auditAll,
                () -> ConcurrentMapBlockingComputeDetector.wovenMonitorReleasing(Table.class));

        assertEquals(List.of("synchronized method ConcurrentMapBlockingComputeDetectorTest$Table.audit (held by another thread)",
                        "synchronized method ConcurrentMapBlockingComputeDetectorTest$Table.auditAll (held by another thread)"),
                findings().stream().map(v -> String.valueOf(v.attributes().get("operation"))).sorted().toList());
        assertEquals(3L, findings().stream().mapToLong(v -> (long) v.attributes().get("calls")).sum());
    }

    @Test
    void aMonitorTheFunctionDoesNotWaitForIsSilent() throws InterruptedException {
        Object monitor = new Object();
        Object earlier = new Object();
        blockedInCompute(Thread.ofVirtual(), monitor, () -> {
            ConcurrentMapBlockingComputeDetector.wovenMonitorEnter(earlier);
            synchronized (earlier) {
                ConcurrentMapBlockingComputeDetector.wovenMonitorReleasing(earlier);
            }
            synchronized (monitor) { // nobody announced this one, as in a class that is not woven
                cache.size();
            }
        }, () -> {
            ConcurrentMapBlockingComputeDetector.wovenMonitorReleasing(earlier);
            ConcurrentMapBlockingComputeDetector.wovenMonitorReleasing(new Table());
            ConcurrentMapBlockingComputeDetector.wovenMonitorReleasing(monitor);
        });

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aMethodThatWaitsForAnotherMonitorDoesNotWaitForItsObject() throws InterruptedException {
        Object monitor = new Object();
        Table table = new Table();
        blockedInCompute(Thread.ofVirtual(), monitor, () -> table.readUnder(monitor),
                () -> ConcurrentMapBlockingComputeDetector.wovenMonitorReleasing(table));

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    /** A pool thread outlives the run, and so would all the run recorded. */
    @Test
    void aThreadThatComputedKeepsNoDetector() throws InterruptedException {
        CountDownLatch computed = new CountDownLatch(1);
        CountDownLatch over = new CountDownLatch(1);
        AtomicReference<ConcurrentMapBlockingComputeDetector> its =
                new AtomicReference<>(new ConcurrentMapBlockingComputeDetector());
        WeakReference<ConcurrentMapBlockingComputeDetector> kept = new WeakReference<>(its.get());
        Thread pooled = Thread.ofPlatform().start(() -> {
            its.get().computing(cache).end();
            its.set(null);
            computed.countDown();
            try {
                over.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        computed.await();
        for (int i = 0; i < 200 && !kept.refersTo(null); i++) {
            System.gc();
            Thread.sleep(10);
        }
        over.countDown();
        pooled.join();

        assertTrue(kept.refersTo(null), "the thread still names the detector of a function that returned");
    }

    /** A thread outside any function may wait for the monitor as long as it likes. */
    @Test
    void aWaitAfterTheFunctionReturnedIsSilent() throws InterruptedException {
        sharedWithAnotherThread(cache);
        Table table = new Table();
        Thread waiting;
        synchronized (table) {
            waiting = Thread.ofVirtual().start(() -> {
                computeWatched(table::read);
                table.audit();
            });
            for (int i = 0; i < 1_000 && waiting.getState() != Thread.State.BLOCKED; i++) {
                Thread.sleep(10);
            }
            assertEquals(Thread.State.BLOCKED, waiting.getState(), "premise: the thread waits for the monitor held here");
            ConcurrentMapBlockingComputeDetector.wovenMonitorReleasing(table);
        }
        waiting.join();

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aFreeMonitorOneAlreadyHeldAndOneOutsideTheFunctionAreSilent() throws InterruptedException {
        sharedWithAnotherThread(cache);
        Object monitor = new Object();
        computeWatched(() -> {
            ConcurrentMapBlockingComputeDetector.wovenMonitorEnter(monitor);
            synchronized (monitor) {
                ConcurrentMapBlockingComputeDetector.wovenMonitorEnter(monitor);
            }
        });
        ConcurrentMapBlockingComputeDetector.wovenMonitorEnter(monitor);

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void theSameCallOutsideTheFunctionIsSilent() throws InterruptedException {
        sharedWithAnotherThread(cache);
        int value = load(cache, "HttpClient.send");
        cache.computeIfAbsent("a", key -> value);

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aMapOneThreadUsesKeepsNobodyWaiting() {
        detector.recordCompute(cache);
        cache.computeIfAbsent("a", key -> load(cache, "Thread.sleep"));

        assertTrue(findings().isEmpty(), findings()::toString);
        assertFalse(detector.analyze().toString().isBlank());
    }

    @Test
    void aMapWithoutBinLocksIsSilent() throws InterruptedException {
        ConcurrentMap<String, Integer> sorted = new ConcurrentSkipListMap<>();
        sharedWithAnotherThread(sorted);
        sorted.computeIfAbsent("a", key -> load(sorted, "Thread.sleep"));

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aSubclassThatLoadsOutsideTheLockIsSilent() throws InterruptedException {
        ConcurrentHashMap<String, Integer> loading = new ConcurrentHashMap<>() {
            @Override
            public Integer computeIfAbsent(String key, Function<? super String, ? extends Integer> mapping) {
                Integer made = mapping.apply(key);
                Integer raced = putIfAbsent(key, made);
                return raced == null ? made : raced;
            }
        };
        sharedWithAnotherThread(loading);
        loading.computeIfAbsent("a", key -> load(loading, "Thread.sleep"));

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void readingAFileIsAMediumFinding() throws InterruptedException {
        sharedWithAnotherThread(cache);
        ConcurrentMapBlockingComputeDetector.Computation function = detector.computing(cache);
        cache.computeIfAbsent("a", key -> {
            ConcurrentMapBlockingComputeDetector.wovenFileIo("Files.readString");
            return 1;
        });
        function.end();

        assertEquals(1, findings().size(), findings()::toString);
        assertEquals(IssueSeverity.MEDIUM, findings().get(0).severity());
    }

    @Test
    void aWovenWaitIsChargedToTheInnermostMap() throws InterruptedException {
        ConcurrentHashMap<String, Integer> inner = new ConcurrentHashMap<>();
        sharedWithAnotherThread(inner);
        ConcurrentMapBlockingComputeDetector.Computation outside = detector.computing(cache);
        ConcurrentMapBlockingComputeDetector.Computation inside = detector.computing(inner);
        inner.computeIfAbsent("a", key -> woven("Object.wait"));
        inside.end();
        cache.computeIfAbsent("a", key -> woven("after the inner function")); // one thread's map
        outside.end();
        inner.computeIfAbsent("b", key -> woven("after both"));

        assertEquals(List.of("Object.wait"),
                findings().stream().map(v -> v.attributes().get("operation")).toList());
    }

    private static int woven(String operation) {
        ConcurrentMapBlockingComputeDetector.wovenBlocking(operation);
        return 1;
    }

    @Test
    void aFunctionIsWatchedOnlyWhileItRuns() throws InterruptedException {
        List<Boolean> watched = new ArrayList<>();
        onAnotherThread(() -> { // a test in the same JVM may have left the runner's thread inside one
            watched.add(ConcurrentMapBlockingComputeDetector.anyFunctionRuns());
            ConcurrentMapBlockingComputeDetector.Computation function = detector.computing(cache);
            watched.add(ConcurrentMapBlockingComputeDetector.anyFunctionRuns());
            function.end();
            watched.add(ConcurrentMapBlockingComputeDetector.anyFunctionRuns());
        });
        assertEquals(List.of(false, true, false), watched);
    }

    @Test
    void oneCacheMadePerRoundIsOneFinding() throws InterruptedException {
        for (int round = 0; round < 3; round++) {
            ConcurrentHashMap<String, Integer> perRound = new ConcurrentHashMap<>();
            sharedWithAnotherThread(perRound);
            perRound.computeIfAbsent("a", key -> load(perRound, "Thread.sleep"));
        }

        assertEquals(1, findings().size(), findings()::toString);
        assertEquals(3L, findings().get(0).attributes().get("calls"));
        assertEquals(3, findings().get(0).attributes().get("maps"));
    }

    @Test
    void aFunctionThatThrowsIsStillReported() throws InterruptedException {
        sharedWithAnotherThread(cache);
        assertThrows(IllegalStateException.class, () -> cache.computeIfAbsent("a", key -> {
            detector.recordBlockingCall(cache, "HttpClient.send");
            throw new IllegalStateException("the service is down");
        }));

        assertEquals(1, findings().size(), findings()::toString);
    }

    @Test
    void nullsAreIgnored() throws InterruptedException {
        sharedWithAnotherThread(cache);
        detector.recordCompute(null);
        cache.computeIfAbsent("a", key -> load(null, "Thread.sleep"));
        cache.computeIfAbsent("b", key -> load(cache, null));

        assertFalse(detector.analyze().hasIssues());
    }
}
