package se.deversity.asynctest.telemetry;

import java.io.Writer;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.HeldLocks;

/**
 * Counts the lock a JDK wrapper holds while it calls a stream of the user's own (#1982).
 *
 * <p>{@code new PrintStream(new Capture())} takes a lock for each {@code println} and calls
 * {@code Capture.write} under it. The wrapper is JDK code, which is never woven, so its lock is not among
 * those the agent saw, and what a correct {@code Capture} writes, a counter, a list, a
 * {@code StringBuilder}, read as shared with no lock. The call stack does show the wrapper: a stream
 * entered through one is held, under its own identity, until the method returns.
 *
 * <p>The stack does not show <em>which</em> wrapper, and two around one stream exclude nobody. Two
 * threads seen inside a stream at once settle that: nothing holds it for the rest of the run.
 */
final class WrappedStreams {

    /** JDK classes whose every method that calls the stream below does so under one lock. */
    private static final Set<String> LOCKING = Set.of("java.io.PrintStream", "java.io.PrintWriter",
            "java.io.BufferedWriter", "java.io.BufferedOutputStream", "sun.nio.cs.StreamEncoder");
    /** How often a thread walks its stack for one stream in one round before it keeps the last answer. */
    static final int MOST_WALKS = 64;
    /** Streams a thread remembers, a power of two; two that share a slot start over. */
    private static final int SLOTS = 8;

    private static final StackWalker WALKER = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    private static final ThreadLocal<WrappedStreams> MINE = ThreadLocal.withInitial(WrappedStreams::new);
    private static final Map<Integer, Inside> INSIDE = new ConcurrentHashMap<>();

    private final int[] identities = new int[SLOTS];
    private final long[] rounds = new long[SLOTS];
    private final int[] walks = new int[SLOTS];
    private final boolean[] wrapped = new boolean[SLOTS];

    private WrappedStreams() { }

    /** The calling thread is at the start of a method of {@code stream} that a wrapper may call. */
    static void entered(Object stream) {
        int identity = System.identityHashCode(stream);
        if (MINE.get().throughAWrapper(stream, identity)
                && INSIDE.computeIfAbsent(identity, key -> new Inside()).admits(stream)) {
            HeldLocks.wrappedStreamEntered(stream);
        } else {
            HeldLocks.wrappedStreamLeft(stream, true); // also a hold an exception left behind
        }
    }

    /** The calling thread is about to return from a method {@link #entered} was called for. */
    static void exited(Object stream) {
        HeldLocks.wrappedStreamLeft(stream, false);
        Inside inside = INSIDE.get(System.identityHashCode(stream));
        if (inside != null) {
            inside.leave();
        }
    }

    /** Forgets every stream, at the start of a run. */
    static void clear() {
        INSIDE.clear();
    }

    private boolean throughAWrapper(Object stream, int identity) {
        long round = HappensBefore.round();
        int slot = identity & (SLOTS - 1);
        if (identities[slot] != identity || rounds[slot] != round) {
            identities[slot] = identity;
            rounds[slot] = round;
            walks[slot] = 0;
        }
        if (walks[slot] < MOST_WALKS) {
            walks[slot]++;
            wrapped[slot] = WALKER.walk(frames -> throughAWrapper(frames.iterator(), stream));
        }
        return wrapped[slot];
    }

    /** Walks from the hook through the stream's own methods, and looks for a wrapper in the JDK frames beyond. */
    private static boolean throughAWrapper(Iterator<StackWalker.StackFrame> frames, Object stream) {
        while (frames.hasNext()) {
            StackWalker.StackFrame frame = frames.next();
            Class<?> type = frame.getDeclaringClass();
            if (type == TelemetryRegistry.class || type == WrappedStreams.class) {
                continue;
            }
            if (locksInWriter(frame)) {
                return true;
            }
            if (type.isInstance(stream)) {
                continue; // its own method or an inherited one; a lock taken there is its own monitor
            }
            if (LOCKING.contains(type.getName())) {
                return true;
            }
            if (type.getClassLoader() != null) {
                return false; // code outside the JDK called the stream itself
            }
        }
        return false;
    }

    /** {@return whether {@code frame} is a {@code write} of {@link Writer} itself, which all lock but {@code write(char[])}} */
    private static boolean locksInWriter(StackWalker.StackFrame frame) {
        return frame.getDeclaringClass() == Writer.class && "write".equals(frame.getMethodName())
                && !"([C)V".equals(frame.getDescriptor());
    }

    /** Which thread is inside a stream through a wrapper, and whether two ever were at once. */
    private static final class Inside {
        private @Nullable Thread thread;
        private int depth;
        private boolean shared;

        /** {@return whether the wrappers of {@code stream} still let one thread in at a time} */
        synchronized boolean admits(Object stream) {
            Thread me = Thread.currentThread();
            if (thread == me) { // NOPMD CompareObjectsWithEquals - the thread, by identity
                depth++;
            } else if (!shared) {
                shared = thread != null && isIn(thread, stream);
                thread = me;
                depth = 1;
            }
            return !shared;
        }

        synchronized void leave() {
            if (thread == Thread.currentThread()) { // NOPMD CompareObjectsWithEquals - the thread, by identity
                depth--;
                if (depth == 0) {
                    thread = null;
                }
            }
        }

        /** {@return whether {@code other} is still in the stream, rather than out of it by an exception} */
        private static boolean isIn(Thread other, Object stream) {
            for (StackTraceElement frame : other.getStackTrace()) {
                for (Class<?> type = stream.getClass(); type != null && type.getClassLoader() != null;
                        type = type.getSuperclass()) {
                    if (type.getName().equals(frame.getClassName())) {
                        return true;
                    }
                }
            }
            return false;
        }
    }
}
