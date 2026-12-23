package com.example.agentfixture;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Streams of the user's own with a plain counter, called directly and through the JDK's locking wrappers. */
public final class CapturingStreams {

    /** Counts the bytes it is given in a plain field, as Jedis's {@code RedisOutputStream} does (#1982). */
    public static class Counting extends OutputStream {
        private final byte[] buffer = new byte[1 << 16];
        private int count;

        @Override
        public void write(int b) {
            buffer[count++ & 0xFFFF] = (byte) b;
        }
    }

    /** Written by every thread directly. */
    public static final class Raced extends Counting {
        private int racedCount;

        @Override
        public void write(int b) {
            racedCount++;
        }
    }

    /** Written only through a {@link PrintStream}. */
    public static final class BehindPrintStream extends Counting {
        private int printedCount;

        @Override
        public void write(int b) {
            printedCount++;
        }
    }

    /** Written only through a {@link BufferedWriter}. */
    public static final class BehindBufferedWriter extends Counting {
        private int bufferedCount;

        @Override
        public void write(int b) {
            bufferedCount++;
        }
    }

    /** Written through a {@link PrintStream} by some threads and directly by others. */
    public static final class BothWays extends Counting {
        private int bothWaysCount;

        @Override
        public void write(int b) {
            bothWaysCount++;
        }
    }

    /** Written only through a {@link PrintStream}, with a lock of its own around one of its two methods. */
    public static final class HalfSynchronized extends OutputStream {
        private int halfSynchronizedCount;

        @Override
        public synchronized void write(int b) {
            halfSynchronizedCount++;
        }

        @Override
        public void flush() {
            halfSynchronizedCount++;
        }
    }

    /** Collects its text in a {@code StringBuilder}, as a captured {@code System.out} is, behind a {@link PrintStream}. */
    public static final class Captured extends OutputStream {
        private final StringBuilder text = new StringBuilder();
        private final List<Integer> bytes = new ArrayList<>();

        @Override
        public void write(int b) {
            text.append((char) b);
            bytes.add(b);
        }
    }

    /** Written by each thread through a {@link PrintStream} of its own, so no lock is common. */
    public static final class WrappedPerThread extends Counting {
        private int perThreadCount;

        @Override
        public void write(int b) {
            int seen = perThreadCount;
            Thread.yield();
            perThreadCount = seen + 1;
        }
    }

    /** A writer whose inherited {@code write(String)} locks and whose {@code write(char[])} does not. */
    public static class Lines extends Writer {
        @Override
        public void write(char[] text, int offset, int length) { }

        @Override
        public void flush() { }

        @Override
        public void close() { }
    }

    /** Written through {@code Writer.write(String)}, which takes the writer's lock. */
    public static final class LockedLines extends Lines {
        private int lockedLines;

        @Override
        public void write(char[] text, int offset, int length) {
            lockedLines++;
        }
    }

    /** Written through {@code Writer.write(char[])}, which takes none. */
    public static final class UnlockedLines extends Lines {
        private int unlockedLines;

        @Override
        public void write(char[] text, int offset, int length) {
            unlockedLines++;
        }
    }

    private final Raced raced = new Raced();
    private final PrintStream print = new PrintStream(new BehindPrintStream(), true, StandardCharsets.UTF_8);
    private final BufferedWriter writer = new BufferedWriter(
            new OutputStreamWriter(new BehindBufferedWriter(), StandardCharsets.UTF_8));
    private final PrintStream captured = new PrintStream(new Captured(), true, StandardCharsets.UTF_8);
    private final PrintStream half = new PrintStream(new HalfSynchronized(), true, StandardCharsets.UTF_8);
    private final WrappedPerThread perThread = new WrappedPerThread();
    private final BothWays bothWays = new BothWays();
    private final PrintStream bothWaysPrint = new PrintStream(bothWays, true, StandardCharsets.UTF_8);
    private final LockedLines locked = new LockedLines();
    private final UnlockedLines unlocked = new UnlockedLines();

    public void writeDirectly() {
        for (int i = 0; i < 10; i++) {
            raced.write(i);
        }
    }

    public void printLines() {
        for (int i = 0; i < 3; i++) {
            print.println(i);
        }
    }

    public void printCaptured() {
        for (int i = 0; i < 3; i++) {
            captured.println(i);
        }
    }

    public void printHalfSynchronized() {
        for (int i = 0; i < 3; i++) {
            half.println(i);
        }
    }

    public void printThroughOwnWrapper() {
        PrintStream own = new PrintStream(perThread, true, StandardCharsets.UTF_8);
        for (int i = 0; i < 20; i++) {
            own.println("line");
        }
    }

    public void writeBuffered() throws IOException {
        for (int i = 0; i < 3; i++) {
            writer.write("line");
            writer.flush();
        }
    }

    public void writeBothWays(boolean directly) {
        for (int i = 0; i < 10; i++) {
            if (directly) {
                bothWays.write(i);
            } else {
                bothWaysPrint.println(i);
            }
        }
    }

    public void writeText() throws IOException {
        for (int i = 0; i < 5; i++) {
            locked.write("line");
        }
    }

    public void writeChars() throws IOException {
        char[] line = {'x'};
        for (int i = 0; i < 5; i++) {
            unlocked.write(line);
        }
    }
}
