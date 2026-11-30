package se.deversity.asynctest.telemetry;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.diagnostics.AtomicNonAtomicUpdateDetector;
import se.deversity.asynctest.diagnostics.HappensBefore;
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

    /**
     * A slot in a field, updated through a {@code VarHandle} (#1654). The updater twins are checked
     * against the JDK in {@code TelemetryRegistryHooksMatchTheJdkTest} and against the detector in the
     * agent's {@code SequenceNumberIncrementWeavingEndToEndTest}: without the agent's opening of
     * {@code java.util.concurrent.atomic} the library cannot name an updater's field, so here the
     * plain hook and its twin would both record nothing.
     */
    static final class Bean {
        volatile int count = 5;
        volatile long tally = 5L;
    }

    private static final VarHandle COUNT_HANDLE;
    private static final VarHandle TALLY_HANDLE;

    static {
        try {
            COUNT_HANDLE = MethodHandles.lookup().findVarHandle(Bean.class, "count", int.class);
            TALLY_HANDLE = MethodHandles.lookup().findVarHandle(Bean.class, "tally", long.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** One field-slot update form: how it reads the slot, its plain hook and its twin. */
    private record SlotForm(String name, String field, Consumer<Bean> read, Consumer<Bean> plain,
                            Consumer<Bean> twin) { }

    private static final List<SlotForm> SLOT_FORMS = List.of(
            intHandle("getAndAddInt",
                    b -> TelemetryRegistry.getAndAddInt(COUNT_HANDLE, b, 2),
                    b -> TelemetryRegistry.getAndAddIntUnrelated(COUNT_HANDLE, b, 2)),
            intHandle("getAndAddAcquireInt",
                    b -> TelemetryRegistry.getAndAddAcquireInt(COUNT_HANDLE, b, 2),
                    b -> TelemetryRegistry.getAndAddAcquireIntUnrelated(COUNT_HANDLE, b, 2)),
            intHandle("getAndAddReleaseInt",
                    b -> TelemetryRegistry.getAndAddReleaseInt(COUNT_HANDLE, b, 2),
                    b -> TelemetryRegistry.getAndAddReleaseIntUnrelated(COUNT_HANDLE, b, 2)),
            longHandle("getAndAddLong",
                    b -> TelemetryRegistry.getAndAddLong(TALLY_HANDLE, b, 2L),
                    b -> TelemetryRegistry.getAndAddLongUnrelated(TALLY_HANDLE, b, 2L)),
            longHandle("getAndAddAcquireLong",
                    b -> TelemetryRegistry.getAndAddAcquireLong(TALLY_HANDLE, b, 2L),
                    b -> TelemetryRegistry.getAndAddAcquireLongUnrelated(TALLY_HANDLE, b, 2L)),
            longHandle("getAndAddReleaseLong",
                    b -> TelemetryRegistry.getAndAddReleaseLong(TALLY_HANDLE, b, 2L),
                    b -> TelemetryRegistry.getAndAddReleaseLongUnrelated(TALLY_HANDLE, b, 2L)));

    private static SlotForm intHandle(String name, Consumer<Bean> plain, Consumer<Bean> twin) {
        return new SlotForm(name, SpinLocks.fieldOf(COUNT_HANDLE),
                b -> TelemetryRegistry.getVolatileInt(COUNT_HANDLE, b), plain, twin);
    }

    private static SlotForm longHandle(String name, Consumer<Bean> plain, Consumer<Bean> twin) {
        return new SlotForm(name, ReferenceSlots.fieldOf(TALLY_HANDLE),
                b -> TelemetryRegistry.getVolatileLong(TALLY_HANDLE, b), plain, twin);
    }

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

    @Test
    void aFieldSlotsPlainHookAfterAnOvertakenReadIsReported() throws InterruptedException {
        for (SlotForm form : SLOT_FORMS) {
            assertTrue(slotReportsAfterAnOvertakenRead(form, form.plain()),
                    form.name() + ": a read of the field, another thread's update, then this update (#1275)");
        }
    }

    @Test
    void aFieldSlotsUnrelatedTwinAfterAnOvertakenReadIsNotReported() throws InterruptedException {
        for (SlotForm form : SLOT_FORMS) {
            assertFalse(slotReportsAfterAnOvertakenRead(form, form.twin()),
                    form.name() + "Unrelated: no read decided this update, so it ends the read (#1654)");
        }
    }

    private static boolean slotReportsAfterAnOvertakenRead(SlotForm form, Consumer<Bean> update)
            throws InterruptedException {
        AsyncTestContext context = new AsyncTestContext(
                AsyncTestConfig.builder().detectAtomicNonAtomicUpdates(true).build());
        context.markInvocationStart();
        AsyncTestContext.install(context);
        try {
            Bean bean = new Bean();
            form.read().accept(bean);
            AtomicNonAtomicUpdateDetector detector = AsyncTestContext.atomicNonAtomicUpdateDetector();
            Thread other = new Thread(() -> detector.agentSwap(HappensBefore.fieldKey(bean, form.field()), form.field()));
            other.start();
            other.join();
            update.accept(bean);
            return detector.analyze().hasIssues();
        } finally {
            AsyncTestContext.uninstall();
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
