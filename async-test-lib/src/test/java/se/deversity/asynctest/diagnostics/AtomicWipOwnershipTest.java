package se.deversity.asynctest.diagnostics;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import se.deversity.asynctest.telemetry.TelemetryRegistry;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The caller that raises a work-in-progress counter from zero owns what the loop touches until it
 * brings the counter back to zero (Reactor's and RxJava's drain loop). The thread that took it
 * before and gave it up released the zero, and the one that raises it from zero next takes it:
 * everything the earlier owner did is ordered before everything the later one does (#1952).
 */
class AtomicWipOwnershipTest {

    /** A thread's id and its clock at one moment. */
    private record Moment(long thread, HappensBefore.Stamp stamp) {
        static Moment now() {
            return new Moment(Thread.currentThread().threadId(), HappensBefore.current());
        }
    }

    private static Moment onThread(Consumer<AtomicReference<Moment>> body) throws InterruptedException {
        AtomicReference<Moment> out = new AtomicReference<>();
        Thread t = new Thread(() -> body.accept(out));
        t.start();
        t.join();
        return out.get();
    }

    @Test
    @DisplayName("a thread that raises the counter from zero is ordered after the one that brought it to zero")
    void raisingFromZeroTakesTheOwnershipTheLastOwnerGaveUp() throws Exception {
        AtomicInteger wip = new AtomicInteger();
        Moment owner = onThread(out -> {
            TelemetryRegistry.getAndIncrementAtomicInteger(wip);
            out.set(Moment.now()); // what the owner did inside the loop
            TelemetryRegistry.decrementAndGetAtomicInteger(wip);
        });
        Moment next = onThread(out -> {
            TelemetryRegistry.getAndIncrementAtomicInteger(wip);
            out.set(Moment.now());
        });

        assertTrue(HappensBefore.ordered(owner.thread(), owner.stamp(), next.thread(), next.stamp()),
                "the earlier owner's work is before the later owner's");
    }

    @Test
    @DisplayName("the same for an AtomicLong counter")
    void aLongCounterAlso() throws Exception {
        AtomicLong wip = new AtomicLong();
        Moment owner = onThread(out -> {
            TelemetryRegistry.getAndIncrementAtomicLong(wip);
            out.set(Moment.now());
            TelemetryRegistry.decrementAndGetAtomicLong(wip);
        });
        Moment next = onThread(out -> {
            TelemetryRegistry.getAndIncrementAtomicLong(wip);
            out.set(Moment.now());
        });

        assertTrue(HappensBefore.ordered(owner.thread(), owner.stamp(), next.thread(), next.stamp()));
    }

    @Test
    @DisplayName("a thread that raises a counter somebody still holds is not ordered after the holder")
    void raisingANonZeroCounterOrdersNothing() throws Exception {
        AtomicInteger wip = new AtomicInteger();
        Moment holder = onThread(out -> {
            TelemetryRegistry.getAndIncrementAtomicInteger(wip);
            out.set(Moment.now()); // still inside: the counter stays at 1
        });
        Moment skipper = onThread(out -> {
            TelemetryRegistry.getAndIncrementAtomicInteger(wip); // 1 to 2: queued behind the holder
            out.set(Moment.now());
        });

        assertFalse(HappensBefore.ordered(holder.thread(), holder.stamp(), skipper.thread(), skipper.stamp()),
                "the holder has not given the loop up, so nothing it does is before this thread's");
    }

    /** A write inside the drain loop, as the validator sees it. */
    private record Write(long thread, HappensBefore.Stamp stamp) implements HappensBefore.Access {
        public long orderThread() { return thread; }
        public boolean orderWrite() { return true; }
        public HappensBefore.Stamp orderStamp() { return stamp; }
    }

    @Test
    @DisplayName("every access made inside a contended drain loop is ordered after the one before it")
    void aContendedDrainLoopIsOneChain() throws Exception {
        AtomicInteger wip = new AtomicInteger();
        java.util.List<Write> trace = new java.util.ArrayList<>();
        Thread[] threads = new Thread[8];
        for (int i = 0; i < threads.length; i++) {
            threads[i] = new Thread(() -> {
                for (int n = 0; n < 500; n++) {
                    if (TelemetryRegistry.getAndIncrementAtomicInteger(wip) != 0) {
                        continue;
                    }
                    do {
                        trace.add(new Write(Thread.currentThread().threadId(), HappensBefore.current()));
                    } while (TelemetryRegistry.decrementAndGetAtomicInteger(wip) != 0);
                }
            });
        }
        for (Thread t : threads) { t.start(); }
        for (Thread t : threads) { t.join(); }

        assertTrue(trace.size() > 1, "the loop ran");
        assertTrue(HappensBefore.everyConflictOrdered(trace, true),
                "the drain loop's owner is alone in it, so its accesses form one chain");
    }

    /** rsocket-java's guard, reduced: the work-in-progress count in the low 32 bits of a volatile long. */
    static final class PackedState {
        static final long WIP = 0xFFFF_FFFFL;
        static final AtomicLongFieldUpdater<PackedState> STATE =
                AtomicLongFieldUpdater.newUpdater(PackedState.class, "state");

        static {
            TelemetryRegistry.atomicUpdaterBound(STATE, PackedState.class.getName() + ".state");
        }

        /** A flag in the high half, so the count's zero is not the field's. */
        volatile long state = 1L << 32;

        /** {@return whether the caller raised the count from zero and so owns the loop} */
        boolean enter() {
            long previous;
            do {
                previous = state;
            } while (!TelemetryRegistry.compareAndSetLongUpdater(STATE, this, previous, previous + 1));
            return (previous & WIP) == 0;
        }

        /** Brings the count back to zero, as rsocket's done() does once nothing more came in. */
        void leave() {
            long current = state;
            TelemetryRegistry.compareAndSetLongUpdater(STATE, this, current, current & ~WIP);
        }
    }

    @Test
    @DisplayName("a compare-and-set that raises a packed count from zero is ordered after the one that cleared it")
    void aPackedCountOnALongUpdaterAlso() throws Exception {
        PackedState packed = new PackedState();
        Moment owner = onThread(out -> {
            assertTrue(packed.enter());
            out.set(Moment.now());
            packed.leave();
        });
        Moment next = onThread(out -> {
            assertTrue(packed.enter());
            out.set(Moment.now());
        });

        assertTrue(HappensBefore.ordered(owner.thread(), owner.stamp(), next.thread(), next.stamp()),
                "the earlier owner cleared the count, the later one raised it from zero");
    }

    @Test
    @DisplayName("a compare-and-set that raises a packed count somebody holds orders nothing")
    void raisingAHeldPackedCountOrdersNothing() throws Exception {
        PackedState packed = new PackedState();
        Moment holder = onThread(out -> {
            assertTrue(packed.enter());
            out.set(Moment.now()); // still inside: the count stays at 1
        });
        Moment skipper = onThread(out -> {
            assertFalse(packed.enter()); // 1 to 2: queued behind the holder
            out.set(Moment.now());
        });

        assertFalse(HappensBefore.ordered(holder.thread(), holder.stamp(), skipper.thread(), skipper.stamp()),
                "the holder has not given the loop up");
    }

    /** Reactor's guard: a volatile int counted through an updater. */
    static final class UpdaterWip {
        static final AtomicIntegerFieldUpdater<UpdaterWip> WIP =
                AtomicIntegerFieldUpdater.newUpdater(UpdaterWip.class, "wip");

        static {
            TelemetryRegistry.atomicUpdaterBound(WIP, UpdaterWip.class.getName() + ".wip");
        }

        volatile int wip;
    }

    @Test
    @DisplayName("the same for a counter on an AtomicIntegerFieldUpdater, Reactor's drain loop")
    void anIntUpdaterCounterAlso() throws Exception {
        UpdaterWip guard = new UpdaterWip();
        Moment owner = onThread(out -> {
            TelemetryRegistry.getAndIncrementIntUpdater(UpdaterWip.WIP, guard);
            out.set(Moment.now());
            TelemetryRegistry.decrementAndGetIntUpdater(UpdaterWip.WIP, guard);
        });
        Moment next = onThread(out -> {
            TelemetryRegistry.getAndIncrementIntUpdater(UpdaterWip.WIP, guard);
            out.set(Moment.now());
        });

        assertTrue(HappensBefore.ordered(owner.thread(), owner.stamp(), next.thread(), next.stamp()));
    }
}
