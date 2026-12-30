package se.deversity.asynctest.example;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.CleanerSelfReferenceLeakDetector;
import se.deversity.asynctest.diagnostics.IssueSeverity;

import java.lang.ref.Cleaner;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test for NativeBuffer.
 *
 * ========================================================================
 * DETECTOR: CleanerSelfReferenceLeakDetector (DetectorType.CLEANER_SELF_REFERENCE_LEAK)
 * ========================================================================
 *
 * A Cleaner keeps the action until the object is unreachable. An action that holds the object
 * keeps it reachable, so neither ever goes.
 *
 * THE BUG:
 *   - NativeBuffer.leakingAction: a lambda that reads the fields of the buffer
 *
 * THE FIX:
 *   - NativeBuffer.action: a record with the memory and the address
 */
class NativeBufferTest {

    private static final Cleaner CLEANER = Cleaner.create();

    private final NativeBuffer.Memory memory = new NativeBuffer.Memory();

    /** Makes a buffer, registers its action and lets go of it. {@return its address} */
    private long useAndDrop(Function<NativeBuffer, Runnable> action) {
        NativeBuffer buffer = new NativeBuffer(memory);
        CLEANER.register(buffer, action.apply(buffer));
        return buffer.address();
    }

    // -----------------------------------------------------------------------
    // Part 1: what each does to the memory.
    // -----------------------------------------------------------------------

    @Test
    void bothActionsFreeTheMemoryWhenTheyRun() {
        for (boolean leaking : new boolean[] {true, false}) {
            NativeBuffer buffer = new NativeBuffer(memory);
            (leaking ? buffer.leakingAction() : buffer.action()).run();
            assertFalse(memory.isTaken(buffer.address()));
        }
    }

    @Test
    void theLeakingBufferIsNeverFreed() throws InterruptedException {
        long leaking = useAndDrop(NativeBuffer::leakingAction);
        long fixed = useAndDrop(NativeBuffer::action);

        for (int i = 0; i < 500 && memory.isTaken(fixed); i++) {
            System.gc();
            Thread.sleep(10);
        }
        assertFalse(memory.isTaken(fixed), "collected, and its action ran");
        assertTrue(memory.isTaken(leaking), "its action holds it, so it was not collected");
    }

    // -----------------------------------------------------------------------
    // Part 2: the detector sees it when the action is registered.
    // -----------------------------------------------------------------------

    @Test
    void leakingAction_isReported() {
        var detector = new CleanerSelfReferenceLeakDetector();
        NativeBuffer buffer = new NativeBuffer(memory);
        detector.recordRegistration(buffer, buffer.leakingAction());

        var v = detector.analyze().structuredViolations.get(0);
        assertEquals("NativeBuffer", v.attributes().get("object"));
        assertEquals("lambda in NativeBuffer", v.attributes().get("action"));
        assertEquals(IssueSeverity.HIGH, v.severity());
    }

    // -----------------------------------------------------------------------
    // Part 3: under the runner. failOn = HIGH turns leakingAction red.
    // -----------------------------------------------------------------------

    private Runnable action(NativeBuffer buffer) {
        return buffer.action();
    }

    @AsyncTest(threads = 4, invocations = 5, includes = {DetectorType.CLEANER_SELF_REFERENCE_LEAK},
               failOn = FailOn.HIGH)
    void buffersUnderTheRunner() {
        NativeBuffer buffer = new NativeBuffer(memory);
        Runnable action = action(buffer);
        AsyncTestContext.cleanerSelfReferenceLeakDetector().recordRegistration(buffer, action);
        CLEANER.register(buffer, action).clean();
        assertFalse(memory.isTaken(buffer.address()));
    }
}
