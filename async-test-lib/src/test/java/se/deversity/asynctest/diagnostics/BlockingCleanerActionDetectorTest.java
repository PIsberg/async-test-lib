package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.ref.Cleaner;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An action that blocks its Cleaner's thread, and the same call where it keeps nobody waiting (#2233). */
class BlockingCleanerActionDetectorTest {

    private final BlockingCleanerActionDetector detector = new BlockingCleanerActionDetector();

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
        cleaner.register(new Object(), action);
    }

    private List<Violation> findings() {
        return detector.analyze().structuredViolations;
    }

    @Test
    void anActionThatBlocksIsReported() throws InterruptedException {
        onACleanersThread(() -> detector.recordBlockingCall("Thread.sleep"));

        assertEquals(1, findings().size(), findings()::toString);
        Violation v = findings().get(0);
        assertEquals(IssueSeverity.MEDIUM, v.severity());
        assertEquals("Thread.sleep", v.attributes().get("operation"));
        assertEquals(1L, v.attributes().get("calls"));
        assertTrue(String.valueOf(v.attributes().get("location")).contains("BlockingCleanerActionDetectorTest"),
                v::toString);
        assertTrue(detector.analyze().toString().contains("close()"), "the report names the fix");
    }

    @Test
    void oneCallInALoopIsOneFinding() throws InterruptedException {
        onACleanersThread(() -> {
            for (int i = 0; i < 3; i++) {
                detector.recordBlockingCall("Thread.sleep");
            }
        });

        assertEquals(1, findings().size(), findings()::toString);
        assertEquals(3L, findings().get(0).attributes().get("calls"));
    }

    @Test
    void twoCallsAreTwoFindings() throws InterruptedException {
        onACleanersThread(() -> {
            detector.recordBlockingCall("Thread.sleep");
            detector.recordBlockingCall("Future.get");
        });

        assertEquals(2, findings().size(), findings()::toString);
    }

    @Test
    void anExplicitCleanRunsOnItsCallerAndIsSilent() {
        boolean[] ran = new boolean[1];
        Cleaner.create().register(new Object(), () -> {
            ran[0] = true;
            detector.recordBlockingCall("Thread.sleep");
        }).clean();

        assertTrue(ran[0], "premise: clean() ran the action here");
        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aWatchedActionHearsTheWovenCallsItMakes() throws InterruptedException {
        BlockingCleanerActionDetector.wovenBlocking("before any action");
        onACleanersThread(detector.watch(() -> {
            assertTrue(BlockingCleanerActionDetector.anyActionRuns());
            BlockingCleanerActionDetector.wovenBlocking("Object.wait");
        }));

        assertEquals(1, findings().size(), findings()::toString);
        assertEquals("Object.wait", findings().get(0).attributes().get("operation"));
    }

    @Test
    void anActionThatCleansAnotherObjectIsStillWatchedAfterwards() throws InterruptedException {
        BlockingCleanerActionDetector other = new BlockingCleanerActionDetector();
        onACleanersThread(detector.watch(() -> {
            other.watch(() -> BlockingCleanerActionDetector.wovenBlocking("inner")).run();
            BlockingCleanerActionDetector.wovenBlocking("outer");
        }));

        assertEquals("outer", findings().get(0).attributes().get("operation"));
        assertEquals("inner", other.analyze().structuredViolations.get(0).attributes().get("operation"));
    }

    /** Runs {@code whileWaiting} once the Cleaner's thread is blocked on {@code monitor}, held here. */
    private void withAnActionWaitingToEnter(Object monitor, Runnable whileWaiting) throws InterruptedException {
        AtomicReference<Thread> cleaner = new AtomicReference<>();
        CountDownLatch entered = new CountDownLatch(1);
        synchronized (monitor) {
            register(Cleaner.create(), detector.watch(() -> {
                cleaner.set(Thread.currentThread());
                BlockingCleanerActionDetector.wovenMonitorEnter(monitor);
                entered.countDown();
            }));
            for (int i = 0; i < 1_000 && !isBlockedOn(monitor, cleaner.get()); i++) {
                System.gc();
                TimeUnit.MILLISECONDS.sleep(10);
            }
            assertTrue(isBlockedOn(monitor, cleaner.get()), "premise: the Cleaner's thread waits for the monitor held here");
            whileWaiting.run();
        }
        assertTrue(entered.await(10, TimeUnit.SECONDS));
    }

    /** A thread also blocks on monitors of the JDK's, while a class loads, so this names the one. */
    private static boolean isBlockedOn(Object monitor, Thread thread) {
        ThreadInfo info = thread == null ? null : ManagementFactory.getThreadMXBean().getThreadInfo(thread.threadId());
        return info != null && info.getThreadState() == Thread.State.BLOCKED && info.getLockInfo() != null
                && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(monitor);
    }

    /** #2237: the hook runs before the block is entered, and nothing names a monitor's owner. */
    @Test
    void aWaitToEnterASynchronizedBlockIsReported() throws InterruptedException {
        withAnActionWaitingToEnter(new Object(), () -> { });

        assertEquals(1, findings().size(), findings()::toString);
        assertEquals("synchronized (held by another thread)", findings().get(0).attributes().get("operation"));
        assertEquals(1L, findings().get(0).attributes().get("calls"));
    }

    @Test
    void aWaitThatHasNotEndedIsReportedToo() throws InterruptedException {
        List<Violation> meanwhile = new ArrayList<>();
        withAnActionWaitingToEnter(new Object(), () -> meanwhile.addAll(findings()));

        assertEquals(1, meanwhile.size(), meanwhile::toString);
    }

    @Test
    void aFreeMonitorOneAlreadyHeldAndACallersThreadAreSilent() throws InterruptedException {
        Object monitor = new Object();
        BlockingCleanerActionDetector.wovenMonitorEnter(monitor);
        onACleanersThread(detector.watch(() -> {
            BlockingCleanerActionDetector.wovenMonitorEnter(monitor);
            synchronized (monitor) {
                BlockingCleanerActionDetector.wovenMonitorEnter(monitor);
            }
            BlockingCleanerActionDetector.wovenMonitorEnter(null);
        }));
        detector.watch(() -> BlockingCleanerActionDetector.wovenMonitorEnter(monitor)).run();

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void nullsAndACleanReport() throws InterruptedException {
        onACleanersThread(() -> detector.recordBlockingCall(null));

        assertFalse(detector.analyze().hasIssues());
        assertFalse(detector.analyze().toString().isBlank());
    }

    /** A holder of the monitor; its {@code synchronized} method is what the Cleaner's action calls. */
    private static final class Table {
        synchronized void free() {
            // nothing: entering is the whole wait
        }
    }

    @Test
    void aWaitToEnterASynchronizedMethodIsSeenFromTheHolder() throws InterruptedException {
        Table table = new Table();
        AtomicReference<Thread> cleaner = new AtomicReference<>();
        CountDownLatch freed = new CountDownLatch(1);
        synchronized (table) {
            register(Cleaner.create(), detector.watch(() -> {
                cleaner.set(Thread.currentThread());
                table.free();
                freed.countDown();
            }));
            for (int i = 0; i < 1_000 && !isBlockedOn(table, cleaner.get()); i++) {
                System.gc();
                TimeUnit.MILLISECONDS.sleep(10);
            }
            assertTrue(isBlockedOn(table, cleaner.get()), "premise: the action waits to enter the method");
            BlockingCleanerActionDetector.wovenMonitorReleasing(new Object()); // another monitor: not this wait
            assertTrue(findings().isEmpty(), findings()::toString);
            BlockingCleanerActionDetector.wovenMonitorReleasing(table);
            BlockingCleanerActionDetector.wovenMonitorReleasing(table); // a second holder of the same wait
        }
        assertTrue(freed.await(10, TimeUnit.SECONDS));

        assertEquals(1, findings().size(), findings()::toString);
        Violation v = findings().get(0);
        assertEquals(1L, v.attributes().get("calls"), "one wait, however many holders release it");
        assertEquals("synchronized method BlockingCleanerActionDetectorTest$Table.free (held by another thread)",
                v.attributes().get("operation"));
        assertTrue(String.valueOf(v.attributes().get("location")).contains("BlockingCleanerActionDetectorTest"),
                v::toString);
    }

    @Test
    void aReleaseWithNoActionRunningLooksAtNothing() {
        BlockingCleanerActionDetector.wovenMonitorReleasing(new Object());
        BlockingCleanerActionDetector.wovenMonitorReleasing(null);
        assertTrue(findings().isEmpty(), findings()::toString);
    }
}
