package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Shutdown hooks one place keeps registering and nobody removes (#2330). None of these reaches the JVM. */
class ShutdownHookMisuseDetectorTest {

    private final ShutdownHookMisuseDetector detector = new ShutdownHookMisuseDetector();

    private List<Violation> findings() {
        return detector.analyze().structuredViolations;
    }

    private Thread open() {
        Thread hook = new Thread(() -> { });
        detector.recordRegistered(hook);
        return hook;
    }

    private void onAnotherThread(Runnable task) throws InterruptedException {
        Thread thread = new Thread(task);
        thread.start();
        thread.join();
    }

    @Test
    void oneMoreEachRoundIsReported() {
        for (int i = 0; i < 3; i++) {
            detector.markInvocationStart();
            open();
        }

        assertEquals(1, findings().size(), findings()::toString);
        Violation v = findings().get(0);
        assertEquals(IssueSeverity.MEDIUM, v.severity());
        assertEquals(3, v.attributes().get("hooks"));
        assertTrue(v.message().startsWith("3 shutdown hooks registered at ShutdownHookMisuseDetectorTest.open("), v::message);
        assertTrue(v.message().contains("from 3 rounds and 1 thread."), v::message);
        assertTrue(detector.analyze().toString().contains("removeShutdownHook"), "the report names the fix");
    }

    @Test
    void twoThreadsThatEachRegisterOneAreToo() throws InterruptedException {
        detector.markInvocationStart();
        open();
        onAnotherThread(this::open);

        assertEquals(2, findings().get(0).attributes().get("threads"));
    }

    @Test
    void theOneOfAComponentThatStaysIsSilent() {
        detector.markInvocationStart();
        open();
        open(); // and that of another one, registered by the same helper
        detector.markInvocationStart();

        assertTrue(findings().isEmpty(), findings()::toString);
        assertFalse(detector.analyze().hasIssues());
    }

    @Test
    void onesThatAreRemovedAreSilent() throws InterruptedException {
        for (int i = 0; i < 3; i++) {
            detector.markInvocationStart();
            Thread hook = open();
            onAnotherThread(() -> detector.recordRemoved(hook));
        }
        open(); // still open when the run ends

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void placesAreCountedApart() {
        detector.markInvocationStart();
        open();
        detector.markInvocationStart();
        detector.recordRegistered(new Thread(() -> { }));

        assertTrue(findings().isEmpty(), "one each: " + findings());
    }

    @Test
    void nothingIsRecordedForNull() {
        detector.recordRegistered(null);
        detector.recordRemoved(null);
        detector.recordRemoved(new Thread(() -> { }));

        assertTrue(findings().isEmpty(), findings()::toString);
    }
}
