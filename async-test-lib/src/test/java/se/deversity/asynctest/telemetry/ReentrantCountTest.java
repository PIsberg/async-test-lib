package se.deversity.asynctest.telemetry;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.diagnostics.AtomicNonAtomicUpdateDetector;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.HeldLocks;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A hand-written reentrant lock counts how often its owner entered with a read and a store of the number whose 0 it swapped
 * for a 1. Nobody else stores into it meanwhile, so no such pair loses an update (#2292). One that somebody makes who did not
 * take the number, or no longer has it, can.
 *
 * <p>The hooks are called as the weaver has a program call them, each thread's part after the other's: what tells the two
 * apart is who took the number, not how the threads met.
 */
class ReentrantCountTest {

    /** The field the handle and the updater name. */
    static final class Bean {
        volatile int state;
    }

    private static final VarHandle HANDLE;

    static {
        try {
            HANDLE = MethodHandles.lookup().findVarHandle(Bean.class, "state", int.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static final AtomicIntegerFieldUpdater<Bean> UPDATER = AtomicIntegerFieldUpdater.newUpdater(Bean.class, "state");

    /** One way to keep the number, through the hooks that the weaver puts in the place of its calls. */
    private record Count(String name, BooleanSupplier take, IntSupplier read, IntConsumer store, Runnable increment) {

        void enterAgain() {
            store.accept(read.getAsInt() + 1);
        }

        void leave() {
            store.accept(read.getAsInt() - 1);
        }

        /** Takes the lock, enters it once more, and leaves it twice. */
        void enterTwice() {
            assertTrue(take.getAsBoolean(), name + ": nobody has it");
            enterAgain();
            leave();
            leave();
        }
    }

    private static List<Count> counts() {
        AtomicInteger atomic = new AtomicInteger();
        Bean byHandle = new Bean();
        Bean byRelease = new Bean();
        Bean byUpdater = new Bean();
        TelemetryRegistry.atomicUpdaterBound(UPDATER, Bean.class.getName() + ".state");
        return List.of(
                new Count("AtomicInteger", () -> TelemetryRegistry.compareAndSetAtomicInteger(atomic, 0, 1),
                        () -> TelemetryRegistry.getAtomicInteger(atomic), n -> TelemetryRegistry.setAtomicInteger(atomic, n),
                        () -> TelemetryRegistry.incrementAndGetAtomicInteger(atomic)),
                new Count("VarHandle", () -> TelemetryRegistry.compareAndSetInt(HANDLE, byHandle, 0, 1),
                        () -> TelemetryRegistry.getVolatileInt(HANDLE, byHandle),
                        n -> TelemetryRegistry.setVolatileInt(HANDLE, byHandle, n),
                        () -> TelemetryRegistry.getAndAddInt(HANDLE, byHandle, 1)),
                new Count("VarHandle, acquire and release", () -> TelemetryRegistry.compareAndSetInt(HANDLE, byRelease, 0, 1),
                        () -> TelemetryRegistry.getAcquireInt(HANDLE, byRelease),
                        n -> TelemetryRegistry.setReleaseInt(HANDLE, byRelease, n),
                        () -> TelemetryRegistry.getAndAddReleaseInt(HANDLE, byRelease, 1)),
                new Count("updater", () -> TelemetryRegistry.compareAndSetIntUpdater(UPDATER, byUpdater, 0, 1),
                        () -> TelemetryRegistry.getIntUpdater(UPDATER, byUpdater),
                        n -> TelemetryRegistry.setIntUpdater(UPDATER, byUpdater, n),
                        () -> TelemetryRegistry.incrementAndGetIntUpdater(UPDATER, byUpdater)));
    }

    @AfterEach
    void forgetTheLocks() {
        SpinLocks.resetForTesting();
        HeldLocks.clear();
    }

    @TestFactory
    @DisplayName("an owner that enters again and leaves loses no update of its count")
    Stream<DynamicTest> theOwnersCountIsItsOwn() {
        return counts().stream().map(count -> DynamicTest.dynamicTest(count.name(),
                () -> assertFalse(isReported(count::enterTwice, count::enterTwice), "one has the lock at a time")));
    }

    @TestFactory
    @DisplayName("one that enters without a look at who has the lock can lose an update")
    Stream<DynamicTest> whoeverFindsItTakenGoesIn() {
        return counts().stream().map(count -> DynamicTest.dynamicTest(count.name(), () -> assertTrue(isReported(() -> {
            assertTrue(count.take().getAsBoolean());
            count.enterAgain();
        }, count::enterAgain), "the second is not the one that took it")));
    }

    @TestFactory
    @DisplayName("an owner loses the increment that another thread makes between its read and its store")
    Stream<DynamicTest> anotherThreadCountsInTheOwnersNumber() {
        return counts().stream().map(count -> DynamicTest.dynamicTest(count.name(), () -> {
            Runnable overwrites = () -> {
                assertTrue(count.take().getAsBoolean());
                assertEquals(1, count.read().getAsInt());
                onAnotherThread(count.increment()); // as one that says it waits
                count.store().accept(2);
                count.store().accept(0);
            };
            assertTrue(isReported(overwrites, overwrites), "a third thread's increment is gone");
        }));
    }

    @TestFactory
    @DisplayName("a step of the number after the lock was left can lose an update")
    Stream<DynamicTest> aStepOutsideTheLock() {
        return counts().stream().map(count -> DynamicTest.dynamicTest(count.name(), () -> {
            Runnable leavesFirst = () -> {
                count.enterTwice();
                count.enterAgain();
                count.store().accept(0);
            };
            assertTrue(isReported(leavesFirst, leavesFirst), "the last step is under no lock");
        }));
    }

    @TestFactory
    @DisplayName("owners that follow one another closely keep their counts apart")
    Stream<DynamicTest> theOwnersMeet() {
        return counts().stream().map(count -> DynamicTest.dynamicTest(count.name(), () -> {
            AtomicInteger arrived = new AtomicInteger(); // the test's own, which no hook sees
            assertFalse(isReportedOf(4, () -> {
                for (int entry = 1; entry <= 3_000; entry++) {
                    arrived.incrementAndGet();
                    while (arrived.get() < 4 * entry) {
                        Thread.onSpinWait(); // so that each time all four find the number free
                    }
                    while (count.read().getAsInt() != 0 || !count.take().getAsBoolean()) {
                        Thread.onSpinWait();
                    }
                    count.enterAgain();
                    count.leave();
                    count.leave();
                }
            }), "one has the lock at a time");
        }));
    }

    @Test
    @DisplayName("one that read the 0 just before the owner took the number changes nothing for the owner")
    void aReaderThatIsLate() throws InterruptedException {
        AtomicInteger state = new AtomicInteger();
        Runnable twice = () -> {
            assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(state, 0, 1));
            TelemetryRegistry.setAtomicInteger(state, TelemetryRegistry.getAtomicInteger(state) + 1);
            onAnotherThread(() -> HappensBefore.acquireVolatile(state, "value", 0L, null)); // what a get's hook does after it
            TelemetryRegistry.setAtomicInteger(state, TelemetryRegistry.getAtomicInteger(state) - 1);
            TelemetryRegistry.setAtomicInteger(state, TelemetryRegistry.getAtomicInteger(state) - 1);
        };
        assertFalse(isReported(twice, twice), "the 0 was there before the owner's 1");
    }

    @Test
    @DisplayName("an owner that let go with a store nobody orders by has the number no more")
    void aPlainStoreLetsGoToo() throws InterruptedException {
        AtomicInteger state = new AtomicInteger();
        Runnable leavesFirst = () -> {
            assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(state, 0, 1));
            TelemetryRegistry.setPlainAtomicIntegerUnrelated(state, 0);
            TelemetryRegistry.setAtomicInteger(state, TelemetryRegistry.getAtomicInteger(state) + 1);
            TelemetryRegistry.setPlainAtomicIntegerUnrelated(state, 0);
        };
        assertTrue(isReported(leavesFirst, leavesFirst), "the step is under no lock");
        assertEquals(0, state.get());
    }

    /** {@return whether a round in which each of {@code parts} runs on a thread of its own, one after the other, is reported} */
    private static boolean isReported(Runnable... parts) throws InterruptedException {
        AsyncTestContext context = new AsyncTestContext(
                AsyncTestConfig.builder().detectAtomicNonAtomicUpdates(true).build());
        context.markInvocationStart();
        AsyncTestContext.install(context);
        try {
            AtomicNonAtomicUpdateDetector detector = AsyncTestContext.atomicNonAtomicUpdateDetector();
            for (Runnable part : parts) {
                onAnotherThread(part);
            }
            return detector.analyze().hasIssues();
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    /** {@return whether a round is reported in which {@code threads} threads run {@code part} at once} */
    private static boolean isReportedOf(int threads, Runnable part) throws InterruptedException {
        return isReported(() -> together(Collections.nCopies(threads, part)));
    }

    /** Runs {@code part} on a new thread, in the caller's run, and waits for it. */
    private static void onAnotherThread(Runnable part) {
        together(List.of(part));
    }

    /** Runs each of {@code parts} on a new thread, in the caller's run, and waits for them all. */
    private static void together(List<Runnable> parts) {
        AsyncTestContext context = AsyncTestContext.get();
        Queue<Throwable> thrown = new ConcurrentLinkedQueue<>();
        List<Thread> threads = parts.stream().map(part -> new Thread(() -> {
            AsyncTestContext.install(context);
            try {
                part.run();
            } catch (Throwable t) { // NOPMD - rethrown on the test's thread
                thrown.add(t);
            } finally {
                AsyncTestContext.uninstall();
            }
        })).toList();
        threads.forEach(Thread::start);
        try {
            for (Thread thread : threads) {
                thread.join();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!thrown.isEmpty()) {
            throw new AssertionError(thrown.peek());
        }
    }
}
