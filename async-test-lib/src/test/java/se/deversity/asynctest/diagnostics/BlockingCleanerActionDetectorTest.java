package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.lang.ref.Cleaner;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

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

    @Test
    void nullsAndACleanReport() throws InterruptedException {
        onACleanersThread(() -> detector.recordBlockingCall(null));

        assertFalse(detector.analyze().hasIssues());
        assertFalse(detector.analyze().toString().isBlank());
    }
}
