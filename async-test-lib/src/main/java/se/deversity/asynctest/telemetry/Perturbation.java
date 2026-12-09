package se.deversity.asynctest.telemetry;

import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.locks.LockSupport;

/**
 * Pauses a round's worker inside a race window while the other workers run on, so a check and its
 * act a few instructions apart, too close for the OS scheduler to split, are split in most rounds
 * ({@code @AsyncTest(perturb = true)}, #2042).
 *
 * <p>A window is one of two things. A woven write to a field of an object whose same field the
 * same worker read earlier in its body and has not written since: the agent calls in before the
 * write instruction, so a pause there falls between the read and the write of a read-modify-write.
 * Or an explicit {@code AsyncTestContext.schedulePoint()}, where the test marks a window itself.
 *
 * <p>Which windows pause is drawn the way PCT draws its change points (Burckhardt et al., ASPLOS
 * 2010): up to {@value #PAUSES_PER_BODY} window indices, each uniform over the number of windows a
 * randomly chosen worker slot met in its previous body execution, or over the first
 * {@value #FIRST_ROUND_HORIZON} in the first round. A pause lasts 20 µs to 1 ms, ends early once
 * every other worker has left its body, and is skipped while another worker is pausing, so no
 * pause is offset by another's. So the cost is at most {@value #PAUSES_PER_BODY} ms per body
 * execution, and the chance of pausing one given window falls as a body has more of them.
 *
 * <p>The round's replay seed and the worker slot decide where and how long; the OS still decides
 * what the other workers do meanwhile, so a seed does not replay an interleaving. Only the workers
 * pause; a thread the body starts runs unperturbed.
 *
 * @since 1.15.2
 */
public final class Perturbation {

    /** The most pauses one body execution takes. */
    static final int PAUSES_PER_BODY = 3;

    /** The horizon of the first round, before any body's window count is known. */
    static final int FIRST_ROUND_HORIZON = 8;

    /** The shortest and longest pause: long enough for another worker to pass a short window. */
    static final long MIN_PAUSE_NANOS = 20_000L;
    static final long MAX_PAUSE_NANOS = 1_000_000L;

    /** How often a pausing worker checks whether the others have left their bodies. */
    private static final long POLL_NANOS = 50_000L;

    /** Fields read and not yet written that one worker tracks at once; older reads drop out. */
    private static final int TRACKED_READS = 8;

    /** How many rounds are perturbing right now, JVM-wide: an access outside them costs one read. */
    private static final AtomicInteger OPEN = new AtomicInteger();

    /** The calling worker's pauses for its current body execution. */
    private static final ThreadLocal<Pauser> CURRENT = new ThreadLocal<>();

    private final long seed;
    private final AtomicIntegerArray windows;
    private final AtomicBoolean closed = new AtomicBoolean();
    /** Workers that have left their body this round: a pause ends once every other one has. */
    private final AtomicInteger finished = new AtomicInteger();
    /** Whether a worker is pausing: one at a time. */
    private final AtomicBoolean pausing = new AtomicBoolean();

    private Perturbation(long seed, AtomicIntegerArray windows) {
        this.seed = seed;
        this.windows = windows;
    }

    /**
     * {@return a perturbation for one round} Close it in a {@code finally}.
     *
     * @param seed    the round's replay seed
     * @param windows per worker slot, the windows it met in its last body execution; one record for
     *                the whole run ({@link #newWindows(int)}), so each round learns from the last;
     *                its length is the round's worker count
     */
    public static Perturbation open(long seed, AtomicIntegerArray windows) {
        OPEN.incrementAndGet();
        return new Perturbation(seed, windows);
    }

    /** {@return a per-slot window record for a run of {@code workers} workers} */
    public static AtomicIntegerArray newWindows(int workers) {
        return new AtomicIntegerArray(workers);
    }

    /** Ends the round and wakes a pausing worker; a second call does nothing. */
    public void close() {
        if (closed.compareAndSet(false, true)) {
            OPEN.decrementAndGet();
        }
    }

    /**
     * Starts the calling worker's body execution: draws which windows it will pause in. Pair with
     * {@link #leave()} in a {@code finally}.
     *
     * @param slot the worker's slot
     */
    public void enter(int slot) {
        SplittableRandom random = new SplittableRandom(seed ^ (0x9E3779B97F4A7C15L * (slot + 1)));
        int[] at = new int[PAUSES_PER_BODY];
        for (int i = 0; i < at.length; i++) {
            // Each draw spans the windows some worker met last round, not only this slot's: which
            // worker takes the short role often depends on arrival order, and a body with one
            // window drawn over another's ten would seldom pause in its own.
            int last = windows.length() == 0 ? 0 : windows.get(random.nextInt(windows.length()));
            at[i] = random.nextInt(last > 0 ? last : FIRST_ROUND_HORIZON);
        }
        Arrays.sort(at);
        CURRENT.set(new Pauser(this, slot, at, random));
    }

    /** Ends the calling worker's body execution and records how many windows it met. */
    public void leave() {
        Pauser pauser = CURRENT.get();
        CURRENT.remove();
        if (pauser != null) {
            finished.incrementAndGet();
            if (pauser.slot < windows.length()) {
                windows.set(pauser.slot, pauser.window);
            }
        }
    }

    /**
     * A woven field access on the calling thread, before the access instruction runs. A write to a
     * field this worker read since its last write of it is a window.
     *
     * @param owner the receiver, or the declaring class of a static field, or {@code null}
     * @param field the {@code declaringClass.field} name
     * @param write whether the access is a write
     */
    static void field(@Nullable Object owner, String field, boolean write) {
        if (OPEN.get() == 0) {
            return;
        }
        Pauser pauser = CURRENT.get();
        if (pauser != null) {
            pauser.field(System.identityHashCode(owner), field, write);
        }
    }

    /** Like {@link #field(Object, String, boolean)}, with the receiver's identity hash in hand. */
    static void field(int identity, String field, boolean write) {
        if (OPEN.get() == 0) {
            return;
        }
        Pauser pauser = CURRENT.get();
        if (pauser != null) {
            pauser.field(identity, field, write);
        }
    }

    /** An explicit window, {@code AsyncTestContext.schedulePoint()}, on the calling thread. */
    public static void window() {
        if (OPEN.get() == 0) {
            return;
        }
        Pauser pauser = CURRENT.get();
        if (pauser != null) {
            pauser.window();
        }
    }

    /**
     * Pauses the calling worker for up to {@code nanos}, unless another worker is pausing already.
     * Ends early once every other worker has left its body, or the round closes.
     */
    private void pause(long nanos) {
        if (!pausing.compareAndSet(false, true)) {
            return;
        }
        try {
            long deadline = System.nanoTime() + nanos;
            long left = nanos;
            // Counting the workers that left, not those inside: a worker still waking from the
            // start barrier has not entered yet, and the pause exists to wait for it.
            int others = windows.length() - 1;
            while (left > 0 && finished.get() < others && !closed.get()) {
                LockSupport.parkNanos(Math.min(left, POLL_NANOS));
                left = deadline - System.nanoTime();
            }
        } finally {
            pausing.set(false);
        }
    }

    /** One worker's drawn windows for one body execution; touched only by that worker's thread. */
    private static final class Pauser {
        final Perturbation owner;
        final int slot;
        final int[] at;
        final SplittableRandom random;
        /** Fields read and not yet written, as identity and name hash; 0 is a free slot. */
        final long[] reads = new long[TRACKED_READS];
        int nextRead;
        int next;
        int window;

        Pauser(Perturbation owner, int slot, int[] at, SplittableRandom random) {
            this.owner = owner;
            this.slot = slot;
            this.at = at;
            this.random = random;
        }

        void field(int identity, String field, boolean write) {
            long key = (long) identity << 32 | field.hashCode() & 0xFFFF_FFFFL | 1L;
            for (int i = 0; i < reads.length; i++) {
                if (reads[i] == key) {
                    if (write) {
                        reads[i] = 0L;
                        window();
                    }
                    return;
                }
            }
            if (!write) {
                reads[nextRead] = key;
                nextRead = (nextRead + 1) % reads.length;
            }
        }

        void window() {
            int here = window;
            window++;
            boolean pause = false;
            while (next < at.length && at[next] <= here) {
                pause |= at[next] == here;
                next++;
            }
            if (pause) {
                owner.pause(random.nextLong(MIN_PAUSE_NANOS, MAX_PAUSE_NANOS + 1));
            }
        }
    }
}
