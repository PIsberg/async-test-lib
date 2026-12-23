package se.deversity.asynctest.telemetry;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import se.deversity.asynctest.diagnostics.HeldLocks;

import java.io.BufferedOutputStream;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which calls into a stream count as made under a JDK wrapper's lock (#1982). */
class WrappedStreamsTest {

    /** Calls what the agent weaves into a stream, and notes whether a write in it counts as guarded. */
    private static final class Asking extends OutputStream {
        final List<Boolean> guarded = new ArrayList<>();
        Runnable inside = () -> { };

        @Override
        public void write(int b) {
            TelemetryRegistry.wrappedStreamEntered(this);
            guarded.add(HeldLocks.lockFingerprint(true) != 0);
            inside.run();
            TelemetryRegistry.wrappedStreamExited(this);
        }

        /** A method no wrapper calls. */
        void report(Runnable reader) {
            reader.run();
        }
    }

    /** The same for a writer. */
    private static final class AskingWriter extends Writer {
        final List<Boolean> guarded = new ArrayList<>();

        @Override
        public void write(char[] text, int offset, int length) {
            TelemetryRegistry.wrappedStreamEntered(this);
            guarded.add(HeldLocks.lockFingerprint(true) != 0);
            TelemetryRegistry.wrappedStreamExited(this);
        }

        @Override
        public void flush() { }

        @Override
        public void close() { }
    }

    private interface Write {
        void to(Asking stream) throws IOException;
    }

    @AfterEach
    void forget() {
        HeldLocks.clear();
        WrappedStreams.clear();
    }

    private static boolean guardedFirst(Write write) throws IOException {
        Asking stream = new Asking();
        write.to(stream);
        return stream.guarded.get(0);
    }

    @Test
    @DisplayName("a write through each locking wrapper is guarded")
    void aLockingWrapperGuards() throws IOException {
        assertTrue(guardedFirst(s -> new PrintStream(s, true, StandardCharsets.UTF_8).print("x")), "PrintStream");
        assertTrue(guardedFirst(s -> new PrintWriter(s, true, StandardCharsets.UTF_8).println("x")), "PrintWriter");
        assertTrue(guardedFirst(s -> {
            BufferedOutputStream out = new BufferedOutputStream(s);
            out.write(1);
            out.flush();
        }), "BufferedOutputStream");
        assertTrue(guardedFirst(s -> {
            BufferedWriter out = new BufferedWriter(new OutputStreamWriter(s, StandardCharsets.UTF_8));
            out.write("x");
            out.flush();
        }), "BufferedWriter");
        assertTrue(guardedFirst(s -> {
            OutputStreamWriter out = new OutputStreamWriter(s, StandardCharsets.UTF_8);
            out.write("x");
            out.flush();
        }), "OutputStreamWriter");
        assertTrue(guardedFirst(s -> new PrintStream(new java.io.FilterOutputStream(s), true, StandardCharsets.UTF_8)
                .print("x")), "a wrapper that does not lock, under one that does");
    }

    @Test
    @DisplayName("a direct write, and one through a wrapper that does not lock, is not guarded")
    void nothingElseGuards() throws IOException {
        assertFalse(guardedFirst(s -> s.write(1)), "direct");
        assertFalse(guardedFirst(s -> s.write(new byte[] {1})), "through the stream's own base class");
        assertFalse(guardedFirst(s -> new java.io.DataOutputStream(s).writeInt(1)), "DataOutputStream.writeInt");
    }

    @Test
    @DisplayName("a Writer whose own write(String, int, int) is called with no lock is not guarded")
    void aWriterThatOverridesTheLockedWrite() throws IOException {
        List<Boolean> guarded = new ArrayList<>();
        Writer writer = new Writer() {
            @Override
            public void write(String text, int offset, int length) {
                TelemetryRegistry.wrappedStreamEntered(this);
                guarded.add(HeldLocks.lockFingerprint(true) != 0);
                TelemetryRegistry.wrappedStreamExited(this);
            }

            @Override
            public void write(char[] text, int offset, int length) { }

            @Override
            public void flush() { }

            @Override
            public void close() { }
        };
        writer.write("x");
        new java.io.BufferedWriter(writer).append("x").flush();
        assertEquals(List.of(false), guarded, "Writer.write(String) only calls the three-argument one");
    }

    @Test
    @DisplayName("the wrapper's lock is not the stream's own monitor")
    void theStreamsMonitorIsAnotherLock() throws IOException {
        Asking stream = new Asking();
        List<long[]> seen = new ArrayList<>();
        stream.inside = () -> seen.add(new long[] {HeldLocks.lockFingerprint(true)});
        new PrintStream(stream, true, StandardCharsets.UTF_8).write(1);
        synchronized (stream) {
            assertNotEquals(HeldLocks.lockFingerprint(stream, true), seen.get(0)[0],
                    "a synchronized reset() excludes no println");
        }
    }

    @Test
    @DisplayName("a long write through a wrapper does not cover the direct write after it")
    void aLongWriteThenADirectOne() throws IOException {
        Asking stream = new Asking();
        new PrintStream(stream, true, StandardCharsets.UTF_8).print("x".repeat(200));
        stream.write(1);
        assertEquals(201, stream.guarded.size());
        assertFalse(stream.guarded.get(200), "the direct write");
        assertFalse(stream.guarded.subList(0, 200).contains(false), "every wrapped one");
    }

    @Test
    @DisplayName("an exception the wrapper swallows ends the hold with it")
    void aSwallowedExceptionEndsTheHold() {
        OutputStream full = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                TelemetryRegistry.wrappedStreamEntered(this);
                assertNotEquals(0, HeldLocks.lockFingerprint(true));
                throw new IOException("disk full");
            }
        };
        new PrintStream(full, true, StandardCharsets.UTF_8).print("x");
        assertEquals(0, HeldLocks.lockFingerprint(true), "println returned, and its lock with it");
    }

    @Test
    @DisplayName("after calls that ended, a swallowed exception leaves the hold for a few reads at most")
    void aSwallowedExceptionAfterCallsThatEnded() {
        boolean[] full = new boolean[1];
        OutputStream disk = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                TelemetryRegistry.wrappedStreamEntered(this);
                for (int i = 0; i < 100; i++) {
                    assertNotEquals(0, HeldLocks.lockFingerprint(true), "read " + i);
                }
                if (full[0]) {
                    throw new IOException("disk full");
                }
                TelemetryRegistry.wrappedStreamExited(this);
            }
        };
        PrintStream print = new PrintStream(disk, true, StandardCharsets.UTF_8);
        print.write(1);
        full[0] = true;
        print.write(2);
        int stale = 0;
        while (HeldLocks.lockFingerprint(true) != 0) {
            stale++;
            assertTrue(stale < 64, "the call that threw is long over");
        }
    }

    @Test
    @DisplayName("a call back into the stream through a helper keeps the hold")
    void aHelperCallsTheStreamBack() {
        Asking stream = new Asking();
        List<Boolean> after = new ArrayList<>();
        stream.inside = () -> {
            stream.inside = () -> { };
            Helper.emit(stream);
            after.add(HeldLocks.lockFingerprint(true) != 0);
        };
        new PrintStream(stream, true, StandardCharsets.UTF_8).write(1);
        assertEquals(List.of(true, true), stream.guarded, "the write and the one inside it");
        assertEquals(List.of(true), after, "the println is still going on");
        assertEquals(0, HeldLocks.lockFingerprint(true));
    }

    /** Code of the user's own between two writes. */
    private static final class Helper {
        static void emit(Asking stream) {
            stream.write(2);
        }
    }

    @Test
    @DisplayName("an InputStream is guarded behind the wrappers that lock, except when BufferedInputStream closes it")
    void inputStreams() throws IOException {
        List<Boolean> guarded = new ArrayList<>();
        java.util.function.Supplier<java.io.InputStream> source = () -> new java.io.InputStream() {
            @Override
            public int read() {
                TelemetryRegistry.wrappedStreamEntered(this);
                guarded.add(HeldLocks.lockFingerprint(true) != 0);
                TelemetryRegistry.wrappedStreamExited(this);
                return 'x';
            }

            @Override
            public void close() {
                read();
            }
        };
        source.get().read();
        new java.io.BufferedInputStream(source.get(), 1).read();
        new java.io.InputStreamReader(source.get(), StandardCharsets.UTF_8).close();
        new java.io.BufferedInputStream(source.get(), 1).close();
        assertEquals(List.of(false, true, true, false), guarded);
    }

    @Test
    @DisplayName("Writer locks in write(String) and write(int), and not in write(char[])")
    void theLockOfWriterItself() throws IOException {
        AskingWriter writer = new AskingWriter();
        writer.write(new char[] {'x'});
        writer.write("x");
        assertEquals(List.of(false, true), writer.guarded);
    }

    @Test
    @DisplayName("each call is judged by how it came in, and nothing is held after it")
    void eachCallIsJudged() throws IOException {
        Asking stream = new Asking();
        PrintStream print = new PrintStream(stream, true, StandardCharsets.UTF_8);
        stream.write(1);
        print.write(2);
        assertEquals(0, HeldLocks.lockFingerprint(true), "the wrapper let go of its lock");
        stream.write(3);
        assertEquals(List.of(false, true, false), stream.guarded);
    }

    @Test
    @DisplayName("the wrapper's lock is no monitor: only the lockset counts it")
    void onlyTheLocksetCountsIt() {
        Asking stream = new Asking();
        List<Boolean> seen = new ArrayList<>();
        stream.inside = () -> {
            seen.add(HeldLocks.anyHeld());
            seen.add(HeldLocks.holds(stream));
        };
        new PrintStream(stream, true, StandardCharsets.UTF_8).write(1);
        assertEquals(List.of(false, false), seen);
    }

    @Test
    @DisplayName("a direct write drops the hold an exception left behind")
    void anExceptionLeavesNothingToRelyOn() {
        Asking stream = new Asking();
        stream.inside = () -> {
            throw new IllegalStateException("disk full");
        };
        PrintStream print = new PrintStream(stream, true, StandardCharsets.UTF_8);
        assertThrows(IllegalStateException.class, () -> print.write(1));
        stream.inside = () -> { };
        stream.write(2);
        assertEquals(List.of(true, false), stream.guarded);
    }

    @Test
    @DisplayName("a thread an exception took out of the stream does not make the next one a second one inside")
    void anExceptionIsNoSecondThread() throws InterruptedException {
        Asking stream = new Asking();
        PrintStream print = new PrintStream(stream, true, StandardCharsets.UTF_8);
        stream.inside = () -> {
            throw new IllegalStateException("disk full");
        };
        CountDownLatch failed = new CountDownLatch(1);
        CountDownLatch checked = new CountDownLatch(1);
        Thread first = new Thread(() -> {
            assertThrows(IllegalStateException.class, () -> print.write(1));
            failed.countDown();
            awaitQuietly(checked);
        });
        first.start();
        awaitQuietly(failed);
        stream.inside = () -> { };
        print.write(2);
        checked.countDown();
        first.join();
        assertEquals(List.of(true, true), stream.guarded);
    }

    @Test
    @DisplayName("two wrappers around one stream exclude nobody, once two threads are seen inside")
    void twoWrappersGuardNothing() throws InterruptedException {
        Asking stream = new Asking();
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch leave = new CountDownLatch(1);
        stream.inside = () -> {
            inside.countDown();
            awaitQuietly(leave);
        };
        Thread first = new Thread(() -> new PrintStream(stream, true, StandardCharsets.UTF_8).write(1));
        first.start();
        awaitQuietly(inside);
        stream.inside = () -> { };
        PrintStream second = new PrintStream(stream, true, StandardCharsets.UTF_8);
        second.write(2);
        leave.countDown();
        first.join();
        second.write(3);
        assertEquals(List.of(true, false, false), stream.guarded, "and it stays so when only one is left");
    }

    @Test
    @DisplayName("a second run that starts meanwhile does not change what the wrapper's lock is called")
    void anotherRunStarts() {
        Asking stream = new Asking();
        List<Long> seen = new ArrayList<>();
        stream.inside = () -> seen.add(HeldLocks.lockFingerprint(true));
        PrintStream print = new PrintStream(stream, true, StandardCharsets.UTF_8);
        print.write(1);
        WrappedStreams.clear();
        print.write(2);
        assertEquals(seen.get(0), seen.get(1), "the same PrintStream guards both");
    }

    @Test
    @DisplayName("the writes after a swallowed exception hold the lock no longer than any other write")
    void writesAfterASwallowedException() {
        boolean[] full = {true};
        OutputStream disk = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                TelemetryRegistry.wrappedStreamEntered(this);
                assertNotEquals(0, HeldLocks.lockFingerprint(true));
                if (full[0]) {
                    throw new IOException("disk full");
                }
                TelemetryRegistry.wrappedStreamExited(this);
            }
        };
        PrintStream print = new PrintStream(disk, true, StandardCharsets.UTF_8);
        print.write(1);
        full[0] = false;
        for (int i = 0; i < 20; i++) {
            print.write(2);
        }
        assertEquals(0, HeldLocks.lockFingerprint(true), "the last println returned");
    }

    @Test
    @DisplayName("an exception out of an inner stream leaves the hold on the outer one, and nothing after it")
    void anExceptionOutOfAnInnerStream() {
        OutputStream broken = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                TelemetryRegistry.wrappedStreamEntered(this);
                throw new IOException("disk full");
            }
        };
        PrintStream log = new PrintStream(broken, true, StandardCharsets.UTF_8);
        Asking outer = new Asking();
        List<Boolean> after = new ArrayList<>();
        outer.inside = () -> {
            log.write(1);
            for (int i = 0; i < 200; i++) {
                after.add(HeldLocks.lockFingerprint(true) != 0);
            }
        };
        PrintStream print = new PrintStream(outer, true, StandardCharsets.UTF_8);
        print.write(1);
        assertFalse(after.contains(false), "the outer println is still going on");
        assertEquals(0, HeldLocks.lockFingerprint(true), "it returned");
        outer.inside = () -> { };
        print.write(2);
        assertEquals(List.of(true, true), outer.guarded);
        assertEquals(0, HeldLocks.lockFingerprint(true));
    }

    @Test
    @DisplayName("a thread that an exception took out of the stream may go on using it without a wrapper")
    void aThreadInTheStreamButNotThroughAWrapper() throws InterruptedException {
        CountDownLatch failed = new CountDownLatch(1);
        CountDownLatch checked = new CountDownLatch(1);
        Asking stream = new Asking();
        stream.inside = () -> {
            throw new IllegalStateException("disk full");
        };
        PrintStream print = new PrintStream(stream, true, StandardCharsets.UTF_8);
        Thread first = new Thread(() -> {
            assertThrows(IllegalStateException.class, () -> print.write(1));
            Runnable reader = () -> {
                failed.countDown();
                awaitQuietly(checked);
            };
            List.of(reader).forEach(stream::report); // called by the JDK, though by no wrapper
        });
        first.start();
        awaitQuietly(failed);
        stream.inside = () -> { };
        print.write(2);
        checked.countDown();
        first.join();
        assertEquals(List.of(true, true), stream.guarded, "one wrapper, and one thread at a time in it");
    }

    @Test
    @DisplayName("a thread still in an outer stream of the same class is not taken to be in the inner one")
    void twoStreamsOfOneClass() throws InterruptedException {
        Asking inner = new Asking();
        inner.inside = () -> {
            throw new IllegalStateException("disk full");
        };
        PrintStream file = new PrintStream(inner, true, StandardCharsets.UTF_8);
        Asking outer = new Asking();
        CountDownLatch failed = new CountDownLatch(1);
        CountDownLatch checked = new CountDownLatch(1);
        outer.inside = () -> {
            assertThrows(IllegalStateException.class, () -> file.write(1));
            failed.countDown();
            awaitQuietly(checked);
        };
        Thread first = new Thread(() -> new PrintStream(outer, true, StandardCharsets.UTF_8).write(1));
        first.start();
        awaitQuietly(failed);
        inner.inside = () -> { };
        file.write(2);
        checked.countDown();
        first.join();
        assertEquals(List.of(true, true), inner.guarded, "one PrintStream around it, and one thread at a time in it");
    }

    @Test
    @DisplayName("a thread in both of two nested streams of one class is in the inner one")
    void insideBothStreamsOfOneClass() throws InterruptedException {
        Asking inner = new Asking();
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch leave = new CountDownLatch(1);
        inner.inside = () -> {
            inside.countDown();
            awaitQuietly(leave);
        };
        Asking outer = new Asking();
        outer.inside = () -> new PrintStream(inner, true, StandardCharsets.UTF_8).write(1);
        Thread first = new Thread(() -> new PrintStream(outer, true, StandardCharsets.UTF_8).write(1));
        first.start();
        awaitQuietly(inside);
        inner.inside = () -> { };
        new PrintStream(inner, true, StandardCharsets.UTF_8).write(2);
        leave.countDown();
        first.join();
        assertEquals(List.of(true, false), inner.guarded, "two wrappers exclude nobody");
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, java.util.concurrent.TimeUnit.SECONDS), "the other thread did not come");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
