package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import se.deversity.asynctest.report.Violation;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The hooks that feed {@code CONCURRENT_MAP_BLOCKING_COMPUTE} (#2325), each alone, inside a function
 * handed to a woven call of a map that two threads compute on.
 */
class AgentMapFunctionHooksTest {

    private interface Loader {
        void load() throws Exception;
    }

    private final Map<Object, Object> cache = new ConcurrentHashMap<>();

    @BeforeEach
    void install() {
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder()
                .includes(new DetectorType[] {DetectorType.CONCURRENT_MAP_BLOCKING_COMPUTE}).build()));
    }

    @AfterEach
    void uninstall() {
        AsyncTestContext.uninstall();
    }

    private static Object loading(Loader loader) {
        try {
            loader.load();
            return 1;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<Violation> findings() {
        return AsyncTestContext.concurrentMapBlockingComputeDetector().analyze().structuredViolations;
    }

    /** Has another thread compute on {@code map}, and then this one, through {@code loader}. */
    private static List<Violation> findingsAfter(Map<Object, Object> map, Loader loader) throws InterruptedException {
        var detector = AsyncTestContext.concurrentMapBlockingComputeDetector();
        Thread other = new Thread(() -> detector.recordCompute(map));
        other.start();
        other.join();
        AgentCollectionHooks.mapComputeIfAbsent(map, "key", key -> loading(loader));
        return findings();
    }

    private void assertReported(String operation, String severity, Loader loader) throws InterruptedException {
        List<Violation> found = findingsAfter(cache, loader);
        assertEquals(1, found.size(), found::toString);
        assertEquals(operation, found.get(0).attributes().get("operation"));
        assertEquals("computeIfAbsent", found.get(0).attributes().get("method"));
        assertEquals(severity, found.get(0).severity().name());
        assertTrue(String.valueOf(found.get(0).attributes().get("location")).contains("AgentMapFunctionHooksTest"),
                "the place is the caller's, not the hook's: " + found);
    }

    private void assertSilent(Loader loader) throws InterruptedException {
        List<Violation> found = findingsAfter(cache, loader);
        assertTrue(found.isEmpty(), found::toString);
    }

    @Test
    void sleep() throws InterruptedException {
        assertReported("Thread.sleep", "HIGH", () -> AgentSleepHooks.sleep(1));
    }

    @Test
    void remoteCall() throws InterruptedException {
        assertReported("InetAddress.getByName", "HIGH", () -> AgentIoHooks.record("db", "InetAddress.getByName"));
    }

    @Test
    void fileRead(@TempDir Path dir) throws Exception {
        Path template = Files.writeString(dir.resolve("template.txt"), "hello");
        assertReported("Files.readString", "MEDIUM", () -> AgentIoHooks.filesReadString(template));
    }

    @Test
    void monitorWait() throws InterruptedException {
        Object monitor = new Object();
        assertReported("Object.wait", "HIGH", () -> {
            synchronized (monitor) {
                AgentMonitorHooks.monitorWait(monitor, 1);
            }
        });
    }

    @Test
    void aPermitNobodyHasLeft() throws InterruptedException {
        Semaphore permits = new Semaphore(0);
        Thread returning = new Thread(() -> {
            while (!permits.hasQueuedThreads()) {
                Thread.onSpinWait();
            }
            permits.release();
        });
        returning.start();
        assertReported("Semaphore.acquire", "HIGH", () -> AgentConcurrencyUtilHooks.acquire(permits));
        returning.join();
    }

    @Test
    void aLockAnotherThreadHolds() throws InterruptedException {
        ReentrantLock lock = new ReentrantLock();
        CountDownLatch held = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            lock.lock();
            try {
                held.countDown();
                while (!lock.hasQueuedThreads()) {
                    Thread.onSpinWait();
                }
            } finally {
                lock.unlock();
            }
        });
        holder.start();
        held.await();
        assertReported("Lock.lock (held by another thread)", "HIGH", () -> {
            AgentLockHooks.lock(lock);
            AgentLockHooks.unlock(lock);
        });
        holder.join();
    }

    @Test
    void everyWovenMethodIsWatched() throws InterruptedException {
        findingsAfter(cache, () -> { });
        AgentCollectionHooks.mapCompute(cache, "key", (key, old) -> loading(() -> AgentSleepHooks.sleep(1)));
        AgentCollectionHooks.mapComputeIfPresent(cache, "key", (key, old) -> loading(() -> AgentSleepHooks.sleep(1)));
        AgentCollectionHooks.mapMerge(cache, "key", 1, (old, more) -> loading(() -> AgentSleepHooks.sleep(1)));

        assertEquals(List.of("compute", "computeIfPresent", "merge"),
                findings().stream().map(v -> v.attributes().get("method")).sorted().toList());
    }

    @Test
    void whatDoesNotBlockIsSilent() throws InterruptedException {
        ReentrantLock free = new ReentrantLock();
        Semaphore permits = new Semaphore(1);
        assertSilent(() -> {
            AgentLockHooks.lock(free);
            AgentLockHooks.unlock(free);
            AgentConcurrencyUtilHooks.acquire(permits);
            AgentConcurrencyUtilHooks.release(permits);
            AgentConcurrencyUtilHooks.join(CompletableFuture.completedFuture((Object) 1));
            AgentIoHooks.streamRead(new ByteArrayInputStream(new byte[] {1}));
            AgentIoHooks.inetGetByName("127.0.0.1");
        });
    }

    @Test
    void theCallBeforeAndAfterTheFunctionIsSilent() throws InterruptedException {
        assertSilent(() -> { });
        AgentSleepHooks.sleep(1);
        assertThrows(IllegalStateException.class, () -> AgentCollectionHooks.mapCompute(cache, "key", (key, old) -> {
            throw new IllegalStateException("no value");
        }));
        AgentSleepHooks.sleep(1);

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aMapWithoutBinLocksIsSilent() throws InterruptedException {
        List<Violation> found = findingsAfter(new ConcurrentSkipListMap<>(), () -> AgentSleepHooks.sleep(1));
        assertTrue(found.isEmpty(), found::toString);
    }

    @Test
    void aFunctionThatHandsTheWorkToAThreadIsSilent() throws InterruptedException {
        assertSilent(() -> {
            Thread loader = new Thread(() -> loading(() -> AgentSleepHooks.sleep(1)));
            loader.start();
            TimeUnit.MILLISECONDS.sleep(5); // unwoven here, so it is not the subject
            loader.join();
        });
    }
}
