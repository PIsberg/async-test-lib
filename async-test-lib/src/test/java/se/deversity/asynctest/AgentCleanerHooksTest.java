package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.io.ByteArrayInputStream;
import java.lang.ref.Cleaner;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The hooks that feed {@code BLOCKING_CLEANER_ACTION} (#2233), each alone, in an action registered
 * through the woven {@code Cleaner.register} and run by a real Cleaner.
 */
class AgentCleanerHooksTest {

    private interface Action {
        void run() throws Exception;
    }

    @BeforeEach
    void install() {
        install(DetectorType.BLOCKING_CLEANER_ACTION);
    }

    private static void install(DetectorType type) {
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder()
                .includes(new DetectorType[] {type}).build()));
    }

    @AfterEach
    void uninstall() {
        AsyncTestContext.uninstall();
    }

    /** Has a Cleaner run {@code action} on its own thread, by dropping the object it belongs to. */
    private static void onACleanersThread(Runnable action) throws InterruptedException {
        CountDownLatch ran = new CountDownLatch(1);
        Cleaner cleaner = Cleaner.create();
        register(cleaner, () -> {
            try {
                action.run();
            } finally {
                ran.countDown();
            }
        });
        for (int i = 0; i < 500 && ran.getCount() > 0; i++) {
            System.gc();
            ran.await(20, TimeUnit.MILLISECONDS);
        }
        assertEquals(0, ran.getCount(), "premise: the dropped object was collected and its action ran");
    }

    private static void register(Cleaner cleaner, Runnable action) {
        AgentConcurrencyUtilHooks.cleanerRegister(cleaner, new Object(), action);
    }

    private static Runnable unchecked(Action action) {
        return () -> {
            try {
                action.run();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
    }

    @Test
    void anActionThatHoldsItsObjectIsReportedAsItWasGiven() {
        AsyncTestContext.uninstall();
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder().includes(new DetectorType[] {
                DetectorType.CLEANER_SELF_REFERENCE_LEAK, DetectorType.BLOCKING_CLEANER_ACTION}).build()));
        StringBuilder handle = new StringBuilder("open");
        AgentConcurrencyUtilHooks.cleanerRegister(Cleaner.create(), handle, () -> handle.setLength(0)).clean();
        assertEquals("", handle.toString(), "clean() still runs it");

        List<Violation> found = AsyncTestContext.cleanerSelfReferenceLeakDetector().analyze().structuredViolations;
        assertEquals(1, found.size(), found::toString);
        assertEquals("lambda in AgentCleanerHooksTest", found.get(0).attributes().get("action"));
        assertTrue(String.valueOf(found.get(0).attributes().get("location")).contains("AgentCleanerHooksTest."), found::toString);
    }

    private static List<Violation> findingsAfter(Action action) throws InterruptedException {
        onACleanersThread(unchecked(action));
        return AsyncTestContext.blockingCleanerActionDetector().analyze().structuredViolations;
    }

    private static void assertReported(String operation, Action action) throws InterruptedException {
        List<Violation> found = findingsAfter(action);
        assertEquals(1, found.size(), found::toString);
        assertEquals(operation, found.get(0).attributes().get("operation"));
        assertTrue(String.valueOf(found.get(0).attributes().get("location")).contains("AgentCleanerHooksTest"),
                "the place is the caller's, not the hook's: " + found);
    }

    private static void assertSilent(Action action) throws InterruptedException {
        List<Violation> found = findingsAfter(action);
        assertTrue(found.isEmpty(), found::toString);
    }

    /** Has the action ask for {@code lock} while another thread has it, released once the action queues for it. */
    private static void whileAnotherHolds(Lock lock, BooleanSupplier queued, Action waitsForIt)
            throws InterruptedException {
        CountDownLatch held = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            lock.lock();
            try {
                held.countDown();
                while (!queued.getAsBoolean()) {
                    TimeUnit.MILLISECONDS.sleep(1);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                lock.unlock();
            }
        });
        assertReported("Lock.lock (held by another thread)", () -> {
            holder.start();
            held.await();
            waitsForIt.run();
        });
        holder.join();
    }

    @Test
    void sleep() throws InterruptedException {
        assertReported("Thread.sleep", () -> AgentSleepHooks.sleep(1));
    }

    @Test
    void monitorWait() throws InterruptedException {
        Object monitor = new Object();
        assertReported("Object.wait", () -> {
            synchronized (monitor) {
                AgentMonitorHooks.monitorWait(monitor, 1);
            }
        });
    }

    @Test
    void conditionAwait() throws InterruptedException {
        ReentrantLock lock = new ReentrantLock();
        Condition condition = lock.newCondition();
        assertReported("Condition.await", () -> {
            lock.lock();
            try {
                AgentMonitorHooks.conditionAwaitNanos(condition, 1);
            } finally {
                lock.unlock();
            }
        });
    }

    @Test
    void joinOfALiveThread() throws InterruptedException {
        CountDownLatch gate = new CountDownLatch(1);
        Thread alive = new Thread(unchecked(gate::await));
        alive.start();
        assertReported("Thread.join", () -> AgentThreadHooks.threadJoin(alive, 1));
        gate.countDown();
        alive.join();
    }

    @Test
    void joinOfAnEndedThreadIsSilent() throws InterruptedException {
        Thread ended = new Thread(() -> { });
        ended.start();
        ended.join();
        assertSilent(() -> AgentThreadHooks.threadJoin(ended));
    }

    @Test
    void aLockAnotherThreadHolds() throws InterruptedException {
        ReentrantLock lock = new ReentrantLock();
        whileAnotherHolds(lock, lock::hasQueuedThreads, () -> {
            AgentLockHooks.lock(lock);
            AgentLockHooks.unlock(lock);
        });
    }

    @Test
    void aWriteLockWaitingForAReader() throws InterruptedException {
        ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        whileAnotherHolds(lock.readLock(), lock::hasQueuedThreads, () -> {
            Lock write = AgentLockHooks.writeLock(lock);
            AgentLockHooks.lockInterruptibly(write);
            AgentLockHooks.unlock(write);
        });
    }

    @Test
    void aReadLockWaitingForAWriter() throws InterruptedException {
        ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        whileAnotherHolds(lock.writeLock(), lock::hasQueuedThreads, () -> {
            Lock read = AgentLockHooks.readLock(lock);
            AgentLockHooks.lock(read);
            AgentLockHooks.unlock(read);
        });
    }

    @Test
    void freeAndReentrantLocksAreSilent() throws InterruptedException {
        ReentrantLock lock = new ReentrantLock();
        ReentrantReadWriteLock readWrite = new ReentrantReadWriteLock();
        assertSilent(() -> {
            AgentLockHooks.lock(lock);
            AgentLockHooks.lock(lock);
            AgentLockHooks.unlock(lock);
            AgentLockHooks.unlock(lock);
            Lock write = AgentLockHooks.writeLock(readWrite);
            Lock read = AgentLockHooks.readLock(readWrite);
            AgentLockHooks.lock(write);
            AgentLockHooks.lock(read);
            AgentLockHooks.unlock(read);
            AgentLockHooks.unlock(write);
        });
    }

    @Test
    void aRemoteCall() throws InterruptedException {
        assertReported("DataSource.getConnection", () -> AgentIoHooks.record(null, "DataSource.getConnection"));
    }

    @Test
    void localFilesAndStreamsAreSilent() throws InterruptedException {
        assertSilent(() -> {
            AgentIoHooks.record(null, "Files.writeString");
            AgentIoHooks.record(null, "FileChannel.force");
            AgentIoHooks.record(new ByteArrayInputStream(new byte[0]), "InputStream.read");
        });
    }

    @Test
    void anActionCleanedByItsCallerIsSilent() {
        AgentConcurrencyUtilHooks.cleanerRegister(Cleaner.create(), new Object(),
                unchecked(() -> AgentSleepHooks.sleep(1))).clean();

        assertFalse(AsyncTestContext.blockingCleanerActionDetector().analyze().hasIssues());
    }

    @Test
    void registerRejectsWhatTheCleanerRejects() {
        assertThrows(NullPointerException.class,
                () -> AgentConcurrencyUtilHooks.cleanerRegister(Cleaner.create(), new Object(), null));
    }

    @Test
    void withoutTheDetectorTheActionStillRuns() throws InterruptedException {
        AsyncTestContext.uninstall();
        install(DetectorType.SLEEP_IN_LOCK);

        onACleanersThread(unchecked(() -> AgentSleepHooks.sleep(1)));
    }
}
