package se.deversity.asynctest.diagnostics;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import se.deversity.asynctest.telemetry.TelemetryRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A thread that reads a number others count on without a pause comes after the one that stored it first, however many of
 * them get between its read and the look at who stored what it read (#1317).
 *
 * <p>Nothing can be put between the two for a method the JDK made final, so the threads race here. Without the note of the
 * latest release that each hook takes before it reads, 79 to 99 of 100 readers were left unordered on 16 cores, and none with it.
 */
@Timeout(120)
class LateReaderOfANumberTest {

    private static final int READERS = 100;

    static final class Fields {
        static final AtomicIntegerFieldUpdater<Fields> NUMBER = AtomicIntegerFieldUpdater.newUpdater(Fields.class, "number");
        static final AtomicLongFieldUpdater<Fields> WIDE = AtomicLongFieldUpdater.newUpdater(Fields.class, "wide");
        static final VarHandle NUMBER_HANDLE;
        static final VarHandle WIDE_HANDLE;

        static {
            try {
                NUMBER_HANDLE = MethodHandles.lookup().findVarHandle(Fields.class, "number", int.class);
                WIDE_HANDLE = MethodHandles.lookup().findVarHandle(Fields.class, "wide", long.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
            TelemetryRegistry.atomicUpdaterBound(NUMBER, Fields.class.getName() + ".number");
            TelemetryRegistry.atomicUpdaterBound(WIDE, Fields.class.getName() + ".wide");
            TelemetryRegistry.varHandleBound(NUMBER_HANDLE, Fields.class.getName() + ".number");
            TelemetryRegistry.varHandleBound(WIDE_HANDLE, Fields.class.getName() + ".wide");
        }

        volatile int number;
        volatile long wide;
    }

    /** A way to read a number, and the ways to store it and to count on. */
    private record Read(String name, Runnable read, Runnable store, Runnable count) {
    }

    @BeforeEach
    void drainTelemetry() {
        TelemetryRegistry.start();
    }

    @AfterEach
    void stopTheDrain() {
        TelemetryRegistry.stop();
    }

    private static List<Read> reads() {
        AtomicInteger number = new AtomicInteger();
        AtomicLong wide = new AtomicLong();
        AtomicIntegerArray numbers = new AtomicIntegerArray(1);
        AtomicLongArray wides = new AtomicLongArray(1);
        Fields fields = new Fields();
        List<Read> reads = new ArrayList<>();
        Runnable set = () -> TelemetryRegistry.setAtomicInteger(number, 1);
        Runnable count = () -> TelemetryRegistry.incrementAndGetAtomicInteger(number);
        reads.add(new Read("AtomicInteger.get", () -> TelemetryRegistry.getAtomicInteger(number), set, count));
        reads.add(new Read("AtomicInteger.getAcquire", () -> TelemetryRegistry.getAcquireAtomicInteger(number), set, count));
        reads.add(new Read("AtomicInteger.intValue", () -> TelemetryRegistry.intValueAtomicInteger(number), set, count));
        reads.add(new Read("AtomicInteger.longValue", () -> TelemetryRegistry.longValueAtomicInteger(number), set, count));
        set = () -> TelemetryRegistry.setAtomicLong(wide, 1);
        count = () -> TelemetryRegistry.incrementAndGetAtomicLong(wide);
        reads.add(new Read("AtomicLong.get", () -> TelemetryRegistry.getAtomicLong(wide), set, count));
        reads.add(new Read("AtomicLong.getAcquire", () -> TelemetryRegistry.getAcquireAtomicLong(wide), set, count));
        reads.add(new Read("AtomicLong.intValue", () -> TelemetryRegistry.intValueAtomicLong(wide), set, count));
        reads.add(new Read("AtomicLong.longValue", () -> TelemetryRegistry.longValueAtomicLong(wide), set, count));
        set = () -> TelemetryRegistry.setAtomicIntegerArray(numbers, 0, 1);
        count = () -> TelemetryRegistry.incrementAndGetAtomicIntegerArray(numbers, 0);
        reads.add(new Read("AtomicIntegerArray.get", () -> TelemetryRegistry.getAtomicIntegerArray(numbers, 0), set, count));
        reads.add(new Read("AtomicIntegerArray.getAcquire", () -> TelemetryRegistry.getAcquireAtomicIntegerArray(numbers, 0), set, count));
        set = () -> TelemetryRegistry.setAtomicLongArray(wides, 0, 1);
        count = () -> TelemetryRegistry.incrementAndGetAtomicLongArray(wides, 0);
        reads.add(new Read("AtomicLongArray.get", () -> TelemetryRegistry.getAtomicLongArray(wides, 0), set, count));
        reads.add(new Read("AtomicLongArray.getAcquire", () -> TelemetryRegistry.getAcquireAtomicLongArray(wides, 0), set, count));
        set = () -> TelemetryRegistry.setIntUpdater(Fields.NUMBER, fields, 1);
        count = () -> TelemetryRegistry.incrementAndGetIntUpdater(Fields.NUMBER, fields);
        reads.add(new Read("AtomicIntegerFieldUpdater.get", () -> TelemetryRegistry.getIntUpdater(Fields.NUMBER, fields), set, count));
        reads.add(new Read("VarHandle.getVolatile of an int", () -> TelemetryRegistry.getVolatileInt(Fields.NUMBER_HANDLE, fields), set, count));
        reads.add(new Read("VarHandle.getAcquire of an int", () -> TelemetryRegistry.getAcquireInt(Fields.NUMBER_HANDLE, fields), set, count));
        set = () -> TelemetryRegistry.setLongUpdater(Fields.WIDE, fields, 1);
        count = () -> TelemetryRegistry.incrementAndGetLongUpdater(Fields.WIDE, fields);
        reads.add(new Read("AtomicLongFieldUpdater.get", () -> TelemetryRegistry.getLongUpdater(Fields.WIDE, fields), set, count));
        reads.add(new Read("VarHandle.getVolatile of a long", () -> TelemetryRegistry.getVolatileLong(Fields.WIDE_HANDLE, fields), set, count));
        reads.add(new Read("VarHandle.getAcquire of a long", () -> TelemetryRegistry.getAcquireLong(Fields.WIDE_HANDLE, fields), set, count));
        return reads;
    }

    @Test
    @DisplayName("whoever reads a number that others count on comes after the store that started it")
    void aLateReaderIsOrdered() throws InterruptedException {
        List<String> late = new ArrayList<>();
        List<Read> reads = reads();
        assertEquals(18, reads.size());
        for (Read read : reads) {
            int unordered = unorderedReaders(read);
            if (unordered > READERS / 10) {
                late.add(read.name() + ": " + unordered);
            }
        }
        assertTrue(late.isEmpty(), "of " + READERS + " readers, so many are not ordered after the store: " + late);
    }

    private static int unorderedReaders(Read read) throws InterruptedException {
        long[] storer = new long[1];
        HappensBefore.Stamp[] stored = new HappensBefore.Stamp[1];
        Thread first = new Thread(() -> {
            storer[0] = Thread.currentThread().threadId();
            stored[0] = HappensBefore.current();
            read.store().run();
        });
        first.start();
        first.join();
        AtomicBoolean done = new AtomicBoolean();
        List<Thread> counting = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Thread thread = new Thread(() -> {
                while (!done.get()) {
                    read.count().run();
                }
            });
            counting.add(thread);
            thread.start();
        }
        AtomicInteger unordered = new AtomicInteger();
        try {
            for (int i = 0; i < READERS; i++) {
                Thread reader = new Thread(() -> {
                    read.read().run();
                    if (!HappensBefore.ordered(storer[0], stored[0], Thread.currentThread().threadId(), HappensBefore.current())) {
                        unordered.incrementAndGet();
                    }
                });
                reader.start();
                reader.join();
            }
        } finally {
            done.set(true);
            for (Thread thread : counting) {
                thread.join();
            }
        }
        return unordered.get();
    }
}
