package se.deversity.asynctest.telemetry;

import java.util.Iterator;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.HeldLocks;
import se.deversity.asynctest.diagnostics.SiteCapture;
import se.deversity.asynctest.diagnostics.WeakInstances;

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
 * than the calls before it did asks the stack again, at doubling distances: a walk costs 2 to 5
 * microseconds, too much for every access. An exception can so leave the lock standing for about as many
 * accesses as the call had made, and never for more than {@link #MOST_BETWEEN} after {@link #MOST_TRUSTED}.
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
    /** The most reads between two that ask the stack, once a call made more than those. */
    private static final int MOST_BETWEEN = 64;
    /** Streams a thread remembers, a power of two; two that share a slot start over. */
    private static final int SLOTS = 8;

    private static final StackWalker WALKER = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    private static final ThreadLocal<WrappedStreams> MINE = ThreadLocal.withInitial(WrappedStreams::new);
    private static final WeakInstances<Wrapper> WRAPPERS = new WeakInstances<>();

    /** Which part of the stack {@link #isInWrapped} asks about. */
    private enum Part {
        /** The stream's method that is running: its caller decides. */
        THIS_CALL,
        /** Any method of the stream the thread is in, but for the one that is running. */
        OUTSIDE_THIS_CALL,
        /** Any method of the stream the thread is in. */
        ANYWHERE
    }

    /** The innermost stream this thread is in through a wrapper, which knows the one outside it. */
    private @Nullable Stay open;

    private final int[] identities = new int[SLOTS];
    private final long[] rounds = new long[SLOTS];
    private final int[] direct = new int[SLOTS];

    private WrappedStreams() { }

    /** The calling thread is at the start of a method of {@code stream} that a wrapper may call. */
    static void entered(Object stream) {
        WrappedStreams mine = MINE.get();
        int identity = System.identityHashCode(stream);
        if (mine.isEnteredAgain(~identity)) {
            return;
        }
        if (Thread.holdsLock(stream)) {
            // Its own monitor: a synchronized method, or a BufferedWriter or BufferedReader, which lock
            // the writer or reader they are given. The lockset does not have it when the JDK took it.
            HeldLocks.callLocking(stream);
        }
        if (mine.comesThroughAWrapper(stream.getClass(), identity)) {
            Wrapper lock = WRAPPERS.computeIfAbsent(stream, () -> new Wrapper(stream.getClass(), ~identity));
            Stay stay = new Stay(lock, mine.open);
            if (lock.admits(stay)) {
                mine.open = stay;
                HeldLocks.mayHoldUnseen(stay);
            }
        }
    }

    /**
     * {@return whether the thread is in the stream already, and this call is inside that one} Forgets the
     * streams an exception took it out of, whichever stream it enters now.
     */
    private boolean isEnteredAgain(int lock) {
        while (open != null && !isInWrapped(open.lock.stream, Part.OUTSIDE_THIS_CALL)) {
            close(open);
        }
        for (Stay stay = open; stay != null; stay = stay.outer) {
            if (stay.identity() == lock) {
                stay.depth++;
                return true;
            }
        }
        return false;
    }

    /** The calling thread is about to return from a method {@link #entered} was called for. */
    static void exited(Object stream) {
        WrappedStreams mine = MINE.get();
        if (mine.open == null) {
            return;
        }
        int lock = ~System.identityHashCode(stream);
        for (Stay stay = mine.open; stay != null; stay = stay.outer) {
            if (stay.identity() == lock) {
                stay.depth--;
                if (stay.depth == 0) {
                    stay.lock.usual = Math.max(stay.lock.usual, Math.min(stay.reads, MOST_TRUSTED));
                    mine.close(stay);
                }
                return;
            }
        }
    }

    /** Ends {@code last}, and any stream inside it that an exception left open. */
    @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // the one stay, by identity
    private void close(Stay last) {
        Stay inner = open;
        while (inner != null) {
            inner.lock.left(inner);
            HeldLocks.unseenReleased(inner);
            open = inner.outer;
            if (inner == last) {
                return;
            }
            inner = open;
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
        boolean wrapped = isInWrapped(stream, Part.THIS_CALL);
        direct[slot] = wrapped ? 0 : direct[slot] + 1;
        return wrapped;
    }

    /**
     * {@return whether the calling thread is in a method of {@code stream} that a locking wrapper called}
     *
     * @param stream the stream's class
     * @param part   which of the stream's methods on the stack count
     */
    private static boolean isInWrapped(Class<?> stream, Part part) {
        return WALKER.walk(frames -> isInWrapped(frames.iterator(), stream, part));
    }

    private static boolean isInWrapped(Iterator<StackWalker.StackFrame> frames, Class<?> stream, Part part) {
        boolean inStream = false;
        boolean skipOne = part == Part.OUTSIDE_THIS_CALL;
        while (frames.hasNext()) {
            StackWalker.StackFrame frame = frames.next();
            Class<?> type = frame.getDeclaringClass();
            if (type == TelemetryRegistry.class || type == WrappedStreams.class) {
                continue;
            }
            if (skipOne && type.getClassLoader() != null) {
                skipOne = false; // the method that is running, of this stream or of another
            } else if (type.isAssignableFrom(stream)) {
                // Its own method, or one it inherits: a lock taken there is its own monitor.
                inStream |= type.getClassLoader() != null;
            } else if (type.getClassLoader() == null) {
                if (inStream && locks(frame, type)) {
                    return true;
                }
            } else {
                if (inStream && part == Part.THIS_CALL) {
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
    private static final class Wrapper {
        private final Class<?> stream;
        /** Not the stream's identity hash, which stands for its monitor, nor any other object's: it is negative. */
        private final int identity;
        private volatile @Nullable Stay stay;
        private volatile boolean shared;
        /** The most lockset reads a call that ended made, up to {@link #MOST_TRUSTED}. */
        private volatile int usual;

        Wrapper(Class<?> stream, int identity) {
            this.stream = stream;
            this.identity = identity;
        }

        /** {@return whether the wrappers still let one thread in at a time, now that this one is in} */
        synchronized boolean admits(Stay entering) {
            Stay other = stay;
            if (!shared && other != null && isIn(other)) {
                shared = true;
            }
            if (shared) {
                return false;
            }
            stay = entering;
            return true;
        }

        /** {@code ended} is over; one that took its place since is not. */
        @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // the one stay, by identity
        synchronized void left(Stay ended) {
            if (stay == ended) {
                stay = null;
            }
        }

        /**
         * {@return whether {@code other} is still going on, rather than ended by an exception} The stack names
         * classes only, so a thread that is in other streams of this class too has to be in one more.
         */
        private boolean isIn(Stay other) {
            int expected = 1;
            for (Stay around = other.outer; around != null; around = around.outer) {
                if (isOfStream(around.lock.stream.getName())) {
                    expected++;
                }
            }
            int entered = 0;
            boolean inStream = false;
            for (StackTraceElement frame : SiteCapture.stackOf(other.thread)) {
                if (isOfStream(frame.getClassName())) {
                    inStream = true;
                } else if (!"java.base".equals(frame.getModuleName())) {
                    inStream = false;
                } else if (inStream && LOCKING.contains(frame.getClassName())) {
                    entered++;
                    inStream = false;
                }
            }
            return entered >= expected;
        }

        private boolean isOfStream(String className) {
            for (Class<?> type = stream; type != null && type.getClassLoader() != null; type = type.getSuperclass()) {
                if (type.getName().equals(className)) {
                    return true;
                }
            }
            return false;
        }
    }

    /** One thread's time in one stream, from the call a wrapper made until that call returns. */
    private static final class Stay implements HeldLocks.UnseenLock {
        private final Wrapper lock;
        private final Thread thread = Thread.currentThread();
        /** The stream the thread was in through a wrapper before this one. */
        private final @Nullable Stay outer;
        /** Calls of the stream it is in. */
        private int depth = 1;
        /** Lockset reads it made in them. */
        private int reads;

        Stay(Wrapper lock, @Nullable Stay outer) {
            this.lock = lock;
            this.outer = outer;
        }

        @Override
        public int identity() {
            return lock.identity;
        }

        @Override
        @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // the one stay, by identity
        public boolean heldNow() {
            if (lock.shared || lock.stay != this) {
                return false;
            }
            reads++;
            int beyond = reads - lock.usual;
            // The 1st, 2nd, 4th, 8th and so on after the usual ones, and then every 64th.
            if (beyond <= 0 || ((beyond & (beyond - 1)) != 0 && beyond % MOST_BETWEEN != 0)) {
                return true;
            }
            if (isInWrapped(lock.stream, Part.ANYWHERE)) {
                return true;
            }
            lock.left(this); // an exception took this thread out of the stream
            return false;
        }
    }
}
