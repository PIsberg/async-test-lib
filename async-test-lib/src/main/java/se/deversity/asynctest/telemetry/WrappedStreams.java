package se.deversity.asynctest.telemetry;

import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.HeldLocks;

/**
 * Counts the lock a JDK wrapper holds while it calls a stream of the user's own (#1982, #2269).
 *
 * <p>{@code new PrintStream(new Capture())} takes a lock for each {@code println} and calls
 * {@code Capture.write} under it. The wrapper is JDK code, which is never woven, so its lock is not among
 * those the agent saw, and what a correct {@code Capture} writes, a counter, a list, a
 * {@code StringBuilder}, read as shared with no lock. The call stack does show the wrapper: a stream
 * entered through one is under a lock of its own until the method returns. That lock is not the
 * stream's monitor, which a {@code synchronized} method of the stream takes and the wrapper does not.
 *
 * <p>The stack does not show <em>which</em> wrapper, and two around one stream exclude nobody. Two
 * threads seen inside a stream at once settle that: nothing guards it for the rest of the run.
 *
 * <p>An exception leaves the stream without telling anyone, so a call that reads the lockset more often
 * than the calls before it did has the stack asked again. A walk costs 2 to 5 microseconds, too much for
 * every access; an exception can leave the lock standing for up to {@link #MOST_TRUSTED} accesses, or
 * {@link #THEN_ONE_IN} after a call that made many.
 */
final class WrappedStreams {

    /** JDK classes whose own methods call the stream below them under one lock, but for {@link #locks}. */
    private static final Set<String> LOCKING = Set.of("java.io.PrintStream", "java.io.PrintWriter",
            "java.io.BufferedWriter", "java.io.BufferedOutputStream", "sun.nio.cs.StreamEncoder",
            "java.io.BufferedInputStream", "sun.nio.cs.StreamDecoder");
    /** How many calls in a row, in a round, may come from no wrapper before a thread stops asking. */
    static final int MOST_DIRECT = 64;
    /** The most lockset reads of a call that are taken on trust, once calls that ended made as many. */
    private static final int MOST_TRUSTED = 8;
    /** How many reads beyond those each ask the stack, and then how seldom one does. */
    private static final int READS_ASKED = 16;
    private static final int THEN_ONE_IN = 64;
    /** Streams a thread remembers, a power of two; two that share a slot start over. */
    private static final int SLOTS = 8;

    private static final StackWalker WALKER = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    private static final ThreadLocal<WrappedStreams> MINE = ThreadLocal.withInitial(WrappedStreams::new);
    private static final Map<Integer, Wrapper> WRAPPERS = new ConcurrentHashMap<>();

    private final int[] identities = new int[SLOTS];
    private final long[] rounds = new long[SLOTS];
    private final int[] direct = new int[SLOTS];

    private WrappedStreams() { }

    /** The calling thread is at the start of a method of {@code stream} that a wrapper may call. */
    static void entered(Object stream) {
        int identity = System.identityHashCode(stream);
        Wrapper wrapper = WRAPPERS.isEmpty() ? null : WRAPPERS.get(identity);
        if (wrapper != null && wrapper.enteredAgain()) {
            return;
        }
        if (Thread.holdsLock(stream)) {
            // Its own monitor: a synchronized caller, or a BufferedWriter or BufferedReader, which lock
            // the writer or reader they are given. The lockset does not have it when the JDK took it.
            HeldLocks.callLocking(stream);
        } else if (MINE.get().comesThroughAWrapper(stream.getClass(), identity)) {
            Wrapper lock = WRAPPERS.computeIfAbsent(identity, key -> new Wrapper(stream.getClass()));
            if (lock.admits()) {
                HeldLocks.mayHoldUnseen(lock);
            }
        }
    }

    /** The calling thread is about to return from a method {@link #entered} was called for. */
    static void exited(Object stream) {
        Wrapper wrapper = WRAPPERS.isEmpty() ? null : WRAPPERS.get(System.identityHashCode(stream));
        if (wrapper != null && wrapper.left()) {
            HeldLocks.unseenReleased(wrapper);
        }
    }

    /** Forgets every stream, at the start of a run. */
    static void clear() {
        WRAPPERS.clear();
    }

    private boolean comesThroughAWrapper(Class<?> stream, int identity) {
        long round = HappensBefore.round();
        int slot = identity & (SLOTS - 1);
        if (identities[slot] != identity || rounds[slot] != round) {
            identities[slot] = identity;
            rounds[slot] = round;
            direct[slot] = 0;
        }
        if (direct[slot] >= MOST_DIRECT) {
            return false;
        }
        boolean wrapped = isInWrapped(stream, true);
        direct[slot] = wrapped ? 0 : direct[slot] + 1;
        return wrapped;
    }

    /**
     * {@return whether the calling thread is in a method of {@code stream} that a locking wrapper called}
     *
     * @param stream      the stream's class
     * @param fromTheHook whether the stream's method is the innermost one, so that its caller decides
     */
    private static boolean isInWrapped(Class<?> stream, boolean fromTheHook) {
        return WALKER.walk(frames -> isInWrapped(frames.iterator(), stream, fromTheHook));
    }

    private static boolean isInWrapped(Iterator<StackWalker.StackFrame> frames, Class<?> stream, boolean fromTheHook) {
        boolean inStream = false;
        while (frames.hasNext()) {
            StackWalker.StackFrame frame = frames.next();
            Class<?> type = frame.getDeclaringClass();
            if (type.isAssignableFrom(stream)) {
                // Its own method, or one it inherits: a lock taken there is its own monitor.
                inStream |= type.getClassLoader() != null;
            } else if (type.getClassLoader() == null) {
                if (inStream && locks(frame, type)) {
                    return true;
                }
            } else if (type != TelemetryRegistry.class && type != WrappedStreams.class) {
                if (inStream && fromTheHook) {
                    return false; // code outside the JDK called the stream itself
                }
                inStream = false;
            }
        }
        return false;
    }

    /** {@return whether {@code frame} is a method that calls the stream below under its lock} */
    private static boolean locks(StackWalker.StackFrame frame, Class<?> type) {
        return LOCKING.contains(type.getName())
                && !("java.io.BufferedInputStream".equals(type.getName()) && "close".equals(frame.getMethodName()));
    }

    /** The lock of whatever wraps one stream, as long as one thread at a time is seen inside. */
    private static final class Wrapper implements HeldLocks.UnseenLock {
        private final Class<?> stream;
        private volatile @Nullable Thread thread;
        private volatile boolean shared;
        /** Calls the thread inside is in, and lockset reads it made in them; its own to change. */
        private int depth;
        private int reads;
        /** The most reads a call that ended made, up to {@link #MOST_TRUSTED}. */
        private int usual;

        Wrapper(Class<?> stream) {
            this.stream = stream;
        }

        /** {@return whether the calling thread was inside already, and now is once more} */
        boolean enteredAgain() {
            if (!heldNow()) {
                return false;
            }
            depth++;
            return true;
        }

        /** {@return whether the wrappers still let one thread in at a time, now that this one is in} */
        synchronized boolean admits() {
            Thread other = thread;
            if (!shared && other != null && isIn(other)) {
                shared = true;
            }
            if (shared) {
                thread = null;
                return false;
            }
            depth = 1;
            reads = 0;
            thread = Thread.currentThread();
            return true;
        }

        /** {@return whether the calling thread left the outermost call it was inside for} */
        synchronized boolean left() {
            if (thread != Thread.currentThread()) { // NOPMD CompareObjectsWithEquals - the thread, by identity
                return false;
            }
            depth--;
            if (depth > 0) {
                return false;
            }
            usual = Math.max(usual, Math.min(reads, MOST_TRUSTED));
            thread = null;
            return true;
        }

        @Override
        public int identity() {
            return System.identityHashCode(this);
        }

        @Override
        public boolean heldNow() {
            if (shared || thread != Thread.currentThread()) { // NOPMD CompareObjectsWithEquals - the thread, by identity
                return false;
            }
            reads++;
            if (reads <= usual || (reads > usual + READS_ASKED && reads % THEN_ONE_IN != 0)) {
                return true;
            }
            if (isInWrapped(stream, false)) {
                return true;
            }
            synchronized (this) {
                if (thread == Thread.currentThread()) { // NOPMD CompareObjectsWithEquals - the thread, by identity
                    thread = null; // an exception took this thread out of the stream
                }
            }
            return false;
        }

        /** {@return whether {@code other} is still in the stream, rather than out of it by an exception} */
        private boolean isIn(Thread other) {
            for (StackTraceElement frame : other.getStackTrace()) {
                for (Class<?> type = stream; type != null && type.getClassLoader() != null;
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
