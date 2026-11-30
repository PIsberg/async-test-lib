package se.deversity.asynctest.telemetry;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.diagnostics.AtomicNonAtomicUpdateDetector;
import se.deversity.asynctest.diagnostics.HeldLocks;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The weaver hands an arithmetic update no read of its method decides to an {@code Unrelated} twin
 * (#1611). After a read that another thread's update overtook, the plain hook is the act half of a
 * check-then-act and is reported (#1249); the twin is one atomic step that ends the read, and is not.
 */
class UnrelatedUpdateTwinsTest {

    private record Form(String name, boolean isLong, Consumer<Object> plain, Consumer<Object> twin) { }

    private static final List<Form> FORMS = List.of(
            new Form("incrementAndGetAtomicInteger", false,
                    a -> TelemetryRegistry.incrementAndGetAtomicInteger((AtomicInteger) a),
                    a -> TelemetryRegistry.incrementAndGetAtomicIntegerUnrelated((AtomicInteger) a)),
            new Form("getAndIncrementAtomicInteger", false,
                    a -> TelemetryRegistry.getAndIncrementAtomicInteger((AtomicInteger) a),
                    a -> TelemetryRegistry.getAndIncrementAtomicIntegerUnrelated((AtomicInteger) a)),
            new Form("decrementAndGetAtomicInteger", false,
                    a -> TelemetryRegistry.decrementAndGetAtomicInteger((AtomicInteger) a),
                    a -> TelemetryRegistry.decrementAndGetAtomicIntegerUnrelated((AtomicInteger) a)),
            new Form("getAndDecrementAtomicInteger", false,
                    a -> TelemetryRegistry.getAndDecrementAtomicInteger((AtomicInteger) a),
                    a -> TelemetryRegistry.getAndDecrementAtomicIntegerUnrelated((AtomicInteger) a)),
            new Form("addAndGetAtomicInteger", false,
                    a -> TelemetryRegistry.addAndGetAtomicInteger((AtomicInteger) a, 2),
                    a -> TelemetryRegistry.addAndGetAtomicIntegerUnrelated((AtomicInteger) a, 2)),
            new Form("getAndAddAtomicInteger", false,
                    a -> TelemetryRegistry.getAndAddAtomicInteger((AtomicInteger) a, 2),
                    a -> TelemetryRegistry.getAndAddAtomicIntegerUnrelated((AtomicInteger) a, 2)),
            new Form("incrementAndGetAtomicLong", true,
                    a -> TelemetryRegistry.incrementAndGetAtomicLong((AtomicLong) a),
                    a -> TelemetryRegistry.incrementAndGetAtomicLongUnrelated((AtomicLong) a)),
            new Form("getAndIncrementAtomicLong", true,
                    a -> TelemetryRegistry.getAndIncrementAtomicLong((AtomicLong) a),
                    a -> TelemetryRegistry.getAndIncrementAtomicLongUnrelated((AtomicLong) a)),
            new Form("decrementAndGetAtomicLong", true,
                    a -> TelemetryRegistry.decrementAndGetAtomicLong((AtomicLong) a),
                    a -> TelemetryRegistry.decrementAndGetAtomicLongUnrelated((AtomicLong) a)),
            new Form("getAndDecrementAtomicLong", true,
                    a -> TelemetryRegistry.getAndDecrementAtomicLong((AtomicLong) a),
                    a -> TelemetryRegistry.getAndDecrementAtomicLongUnrelated((AtomicLong) a)),
            new Form("addAndGetAtomicLong", true,
                    a -> TelemetryRegistry.addAndGetAtomicLong((AtomicLong) a, 2L),
                    a -> TelemetryRegistry.addAndGetAtomicLongUnrelated((AtomicLong) a, 2L)),
            new Form("getAndAddAtomicLong", true,
                    a -> TelemetryRegistry.getAndAddAtomicLong((AtomicLong) a, 2L),
                    a -> TelemetryRegistry.getAndAddAtomicLongUnrelated((AtomicLong) a, 2L)));

    @AfterEach
    void reset() {
        SpinLocks.resetForTesting();
        HeldLocks.clear();
    }

    @Test
    void thePlainHookAfterAnOvertakenReadIsReported() throws InterruptedException {
        for (Form form : FORMS) {
            assertTrue(reportsAfterAnOvertakenRead(form, form.plain()),
                    form.name() + ": a read, another thread's update, then this update is a check-then-act");
        }
    }

    @Test
    void theUnrelatedTwinAfterAnOvertakenReadIsNotReported() throws InterruptedException {
        for (Form form : FORMS) {
            assertFalse(reportsAfterAnOvertakenRead(form, form.twin()),
                    form.name() + "Unrelated: no read decided this update, so it ends the read as a swap");
        }
    }

    private static boolean reportsAfterAnOvertakenRead(Form form, Consumer<Object> update)
            throws InterruptedException {
        AsyncTestContext context = new AsyncTestContext(
                AsyncTestConfig.builder().detectAtomicNonAtomicUpdates(true).build());
        context.markInvocationStart();
        AsyncTestContext.install(context);
        try {
            Object atomic;
            if (form.isLong()) {
                AtomicLong total = new AtomicLong(5L);
                TelemetryRegistry.getAtomicLong(total);
                atomic = total;
            } else {
                AtomicInteger count = new AtomicInteger(5);
                TelemetryRegistry.getAtomicInteger(count);
                atomic = count;
            }
            AtomicNonAtomicUpdateDetector detector = AsyncTestContext.atomicNonAtomicUpdateDetector();
            Thread other = new Thread(() -> detector.agentSwap(atomic));
            other.start();
            other.join();
            update.accept(atomic);
            return detector.analyze().hasIssues();
        } finally {
            AsyncTestContext.uninstall();
        }
    }
}
