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

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, java.util.concurrent.TimeUnit.SECONDS), "the other thread did not come");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
