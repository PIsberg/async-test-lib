package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ConcurrentSkipListMap;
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
