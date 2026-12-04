package se.deversity.asynctest.runner;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.E2E;
import se.deversity.asynctest.Preset;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A timeout under heavy field tracking says that it may be a slow test, not a stuck one (#1729). */
@E2E
class FieldTrackingTimeoutTest {

    private static final String NOTE = "field accesses were tracked during this run";

    @AfterEach
    void stop() {
        TelemetryRegistry.stop();
    }

    @Test
    void aTimeoutAfterMillionsOfTrackedAccessesSaysSo() {
        TelemetryRegistry.start();
        String message = timeoutOf(() -> {
            Object owner = new Object(); // one per thread: nearly every read is a repeat, and counts all the same
            long thread = Thread.currentThread().threadId();
            while (!Thread.currentThread().isInterrupted()) {
                TelemetryRegistry.recordAccess(owner, null, null, thread, "C.p", false, false,
                        Integer.MIN_VALUE, false, false);
            }
        });
        assertTrue(message.contains(NOTE), message);
        assertTrue(message.contains("includes="), "and what to do about it: " + message);
    }

    @Test
    void aTimeoutOfAStuckTestDoesNot() {
        TelemetryRegistry.start();
        String message = timeoutOf(() -> Thread.sleep(60_000));
        assertFalse(message.contains(NOTE), message);
    }

    private static String timeoutOf(AsyncTestRunner.Body body) {
        return assertThrows(AssertionError.class, () -> AsyncTestRunner.run("slow",
                AsyncTestConfig.builder().licenseMockMode(true).preset(Preset.NONE).useVirtualThreads(false)
                        .threads(2).invocations(1).timeoutMs(5_000).build(), body)).getMessage();
    }
}
