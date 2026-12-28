package se.deversity.asynctest.telemetry;

import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.locks.LockSupport;

import se.deversity.asynctest.diagnostics.IdentityMap;

/**
 * Pauses a round's worker inside a race window while the other workers run on, so a check and its
 * act a few instructions apart, too close for the OS scheduler to split, are split in most rounds
 * ({@code @AsyncTest(perturb = true)}, #2042).
 *
 * <p>A window is one of three things. A woven write to a field of an object whose same field the
 * same worker read earlier in its body and has not written since: the agent calls in before the
 * write instruction, so a pause there falls between the read and the write of a read-modify-write.
 * A woven write of a map key ({@code put}, {@code putIfAbsent}, {@code remove}, a {@code compute}
 * or {@code merge}) after the same worker's {@code get}, {@code getOrDefault} or
 * {@code containsKey} of that key in that map, the check-then-act on a key (#2072), with
 * {@code collections=true}; on a {@code ConcurrentMap}, {@code computeIfAbsent} and
 * {@code remove(key, value)} are not, since they check and act in one step and carry no value
 * read before them. A key is the same key when it is equal, for a {@code String}, a boxed
 * primitive or a {@code UUID}, and only when it is the same object otherwise. Or an explicit {@code AsyncTestContext.schedulePoint()}, where the test
 * marks a window itself.
 *
 * <p>Which windows pause is drawn the way PCT draws its change points (Burckhardt et al., ASPLOS
 * 2010): up to {@value #PAUSES_PER_BODY} window indices, each uniform over the number of windows a
 * randomly chosen worker slot met in its previous body execution, or over the first
 * {@value #FIRST_ROUND_HORIZON} in the first round. A pause lasts 20 µs to 1 ms, ends early once
 * every other worker has left its body, and is skipped while another worker is pausing, so no
 * pause is offset by another's. So a worker's own pauses cost at most {@value #PAUSES_PER_BODY} ms
 * per body execution, and the chance of pausing one given window falls as a body has more of them.
 *
 * <p>Except a shared one (#2074). Only a window two workers reach can be lost to a race, and a body
 * that first updates sixty objects of its own would pause in the shared one behind them in about one
 * round in twenty. So the run remembers which windows, an object's field or a map's key, two threads
 * have both reached, and counts a {@code schedulePoint()} as one, since the test marked it. Once a
 * worker has met such windows, one of a body's {@value #PAUSES_PER_BODY} pauses is drawn over those
 * alone, and the others over all of them as before. A thread or task the round adopts draws the same
 * way, over the shared windows recent adoptees met (#2224).
 *
 * <p>A thread a worker starts, and a task a worker hands to an executor, pause too (#2073), when
 * the agent weaves the start or the submit ({@code collections=true}): the round adopts the thread
 * at its first window and the task where it starts to run, each under the next slot after the
 * workers, drawing over the windows recent adopted threads and tasks met. An adopted thread's pause
 * ends once every worker has left its body, and the adopted ones share {@value #PAUSES_PER_BODY}
 * pauses per worker per round, so a body that hands out many tasks still pays at most
 * {@value #PAUSES_PER_BODY} ms per worker for theirs; when the last round adopted more than that,
 * each adoption is admitted to one pause with the chance that spreads the budget over all of them.
 * A thread or task they start in turn is adopted as well.
 *
 * <p>The round's replay seed and the slot decide where and how long; the OS still decides what the
 * other threads do meanwhile, and the order adopted threads reach their first window, so a seed
 * does not replay an interleaving.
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

    /** How many of the last adopting round's threads' and tasks' window counts the record keeps. */
    static final int ADOPTED_RECORD = 8;

    /** Windows the run's record can remember as reached, and by whom (#2074); a power of two. */
    private static final int REACHED = 1024;

    /** The low bits of a {@link #REACHED} entry: who reached it, the slot plus one, or {@link #BY_MANY}. */
    private static final int WHO = 0xFFF;

    /** More than one thread reached the window. */
    private static final int BY_MANY = WHO;

    /** Fields read and not yet written that one worker tracks at once; older reads drop out. */
    private static final int TRACKED_READS = 8;

    /** How many rounds are perturbing right now, JVM-wide: an access outside them costs one read. */
    private static final AtomicInteger OPEN = new AtomicInteger();

    /** The calling worker's pauses for its current body execution. */
    private static final ThreadLocal<Pauser> CURRENT = new ThreadLocal<>();

    /** Threads a perturbed round started, before their first window: thread to round (#2073). */
    private static final Map<Thread, Perturbation> ADOPTED = new IdentityMap<>();

    /** What {@link #taskStarting} returns for a thread that had no pauses to restore. */
    private static final Object NONE = new Object();

    private final long seed;
    private final AtomicIntegerArray windows;
    private final AtomicBoolean closed = new AtomicBoolean();
    /** Workers that have left their body this round: a pause ends once every other one has. */
    private final AtomicInteger finished = new AtomicInteger();
    /** Whether a worker is pausing: one at a time. */
    private final AtomicBoolean pausing = new AtomicBoolean();
    /** Threads and tasks this round adopted so far: each takes the next slot after the workers. */
    private final AtomicInteger adoptions = new AtomicInteger();
    /** Pauses adopted threads and tasks took this round: they share {@value #PAUSES_PER_BODY} per worker. */
    private final AtomicInteger adoptedPauses = new AtomicInteger();
    /** Of those, the ones that passed the budget and paused. */
    private final AtomicInteger adoptedPausesTaken = new AtomicInteger();

    private Perturbation(long seed, AtomicIntegerArray windows) {
        this.seed = seed;
        this.windows = windows;
    }

    /**
     * {@return a perturbation for one round} Close it in a {@code finally}.
     *
     * @param seed    the round's replay seed
     * @param windows per worker slot, the windows it met in its last body execution, then how many
     *                threads and tasks the last adopting round adopted and the windows up to
     *                {@value #ADOPTED_RECORD} of them met, then per worker slot the shared windows
     *                among those it met, the same for each recorded thread or task, then who reached
     *                which window; one record for the whole run, from {@link #newWindows(int)}, so each
     *                round learns from the last
     */
    public static Perturbation open(long seed, AtomicIntegerArray windows) {
        OPEN.incrementAndGet();
        return new Perturbation(seed, windows);
    }

    /** {@return a per-slot window record for a run of {@code workers} workers} */
    public static AtomicIntegerArray newWindows(int workers) {
        return new AtomicIntegerArray(2 * workers + 1 + 2 * ADOPTED_RECORD + REACHED);
    }

    /** {@return how many pauses adopted threads and tasks share this round} */
    int budget() {
        return workers() * PAUSES_PER_BODY;
    }

    /** {@return how many pauses adopted threads and tasks took} For tests. */
    int adoptedPausesTaken() {
        return adoptedPausesTaken.get();
    }

    /** {@return the round's worker count} */
    private int workers() {
        return (windows.length() - 1 - 2 * ADOPTED_RECORD - REACHED) / 2;
    }

    /** {@return where the record keeps how many shared windows the worker in {@code slot} met} */
    private int sharedCount(int slot) {
        return workers() + 1 + ADOPTED_RECORD + slot;
    }

    /** {@return the same for an adopted thread or task whose window count is kept at {@code record}} */
    private int adoptedSharedCount(int record) {
        return record + ADOPTED_RECORD + workers();
    }

    /**
     * Notes that {@code slot} reached the window {@code key} names, and {@return whether another
     * thread has reached it too, in this round or an earlier one} An entry many threads reached stays;
     * one a single thread reached gives way to the next window that falls on it, so the fresh objects
     * of every body do not fill the record. Two threads noting at once may lose one note, which costs
     * a round of learning.
     */
    private boolean reachedByMany(long key, int slot) {
        long mixed = key * 0x9E3779B97F4A7C15L;
        int entry = windows.length() - REACHED + (int) (mixed >>> 54);
        int tag = (int) (mixed >>> 22) & ~WHO;
        int me = Math.min(slot + 1, BY_MANY - 1);
        int known = windows.get(entry);
        if (known != 0 && (known & ~WHO) == tag) {
            int who = known & WHO;
            if (who != me && who != BY_MANY) {
                windows.set(entry, tag | BY_MANY);
            }
            return who != me;
        }
        if ((known & WHO) != BY_MANY) {
            windows.set(entry, tag | me);
        }
        return false;
    }

    /** {@return how many pauses the calling worker's draw has chosen so far in this body} For tests. */
    static int pausesChosen() {
        Pauser pauser = CURRENT.get();
        return pauser == null ? 0 : pauser.chosen;
    }

    /** Ends the round and wakes a pausing worker; a second call does nothing. */
    public void close() {
        if (closed.compareAndSet(false, true)) {
            OPEN.decrementAndGet();
            if (!ADOPTED.isEmpty()) {
                ADOPTED.values().removeIf(this::equals); // started, but never reached a window
            }
            int adopted = adoptions.get();
            if (adopted > 0) {
                // The record of recent adoptees holds this round's, so older counts do not outvote
                // them; a slot whose adoptee met no window keeps the count it had.
                windows.set(workers(), adopted);
                for (int i = adopted; i < ADOPTED_RECORD; i++) {
                    windows.set(workers() + 1 + i, 0);
                    windows.set(adoptedSharedCount(workers() + 1 + i), 0);
                }
            }
        }
    }

    /**
     * Starts the calling worker's body execution: draws which windows it will pause in. Pair with
     * {@link #leave()} in a {@code finally}.
     *
     * @param slot the worker's slot
     */
    public void enter(int slot) {
        CURRENT.set(draw(slot, -1));
    }

    /**
     * {@return the pauses of one body execution, a worker's, or an adopted thread's or task's}
     *
     * @param slot   the seed's slot: a worker's, or one after the workers for an adoption
     * @param record for an adoption, its entry in the record of recent adoptees; {@code -1} for a worker
     */
    private Pauser draw(int slot, int record) {
        boolean adopted = record >= 0;
        SplittableRandom random = new SplittableRandom(seed ^ (0x9E3779B97F4A7C15L * (slot + 1)));
        int[] at = new int[PAUSES_PER_BODY];
        int atShared = -1;
        for (int i = 0; i < at.length; i++) {
            // Each draw spans the windows some worker met last round, not only this slot's: which
            // worker takes the short role often depends on arrival order, and a body with one
            // window drawn over another's ten would seldom pause in its own.
            // An adopted thread or task draws over what a recent adoptee met, from a random one with
            // a count: the workers that hand the work on may meet none, and the most any adoptee met
            // would let one long-lived thread dilute every short task's draw.
            int met = adopted ? recentAdoptee(random) : workers() == 0 ? -1 : random.nextInt(workers());
            int last = met < 0 ? 0 : windows.get(met);
            int shared = i > 0 || met < 0 ? 0
                    : windows.get(adopted ? adoptedSharedCount(met) : sharedCount(met));
            if (shared > 0) {
                atShared = random.nextInt(shared);
                at[i] = -1; // spent on the shared windows, so no window of the whole body has it
            } else {
                at[i] = random.nextInt(last > 0 ? last : FIRST_ROUND_HORIZON);
            }
        }
        Arrays.sort(at);
        return new Pauser(this, slot, at, atShared, random, record);
    }

    /** {@return where the window count of a recent adoptee is, from a random start, or -1 when none is known} */
    private int recentAdoptee(SplittableRandom random) {
        int start = random.nextInt(ADOPTED_RECORD);
        for (int i = 0; i < ADOPTED_RECORD; i++) {
            int record = workers() + 1 + (start + i) % ADOPTED_RECORD;
            if (windows.get(record) > 0) {
                return record;
            }
        }
        return -1;
    }

    /** {@return the pauses of the next thread or task this round adopts} */
    private Pauser adopt() {
        int k = adoptions.getAndIncrement();
        Pauser pauser = draw(windows.length() + k, workers() + 1 + k % ADOPTED_RECORD);
        // Admitted with the chance that spreads the budget over as many adoptions as the last round
        // made, one pause each, so the thousandth task of a round can pause, not only the first few.
        int last = windows.get(workers());
        if (last > budget()) {
            if (pauser.random.nextInt(last) >= budget()) {
                pauser.keepNone();
            } else {
                pauser.keepOne();
            }
        }
        return pauser;
    }

    /**
     * A woven {@code Thread.start} on the calling thread, before the child starts: a perturbed
     * round's worker, or a thread the round adopted, hands the round to the child, which joins it at
     * its first window. Not a window.
     *
     * @param child the thread about to start
     */
    public static void starting(Thread child) {
        if (OPEN.get() == 0) {
            return;
        }
        Pauser pauser = current();
        if (pauser != null && !pauser.owner.closed.get()) {
            Perturbation owner = pauser.owner;
            ADOPTED.put(child, owner);
            if (owner.closed.get()) {
                ADOPTED.remove(child, owner); // closed meanwhile: its close() has already swept
            }
        }
    }

    /**
     * A woven executor submit on the calling thread. Pass what it returns to {@link #taskStarting}
     * where the task begins to run.
     *
     * @return the calling thread's perturbed round, or {@code null} outside one
     */
    public static @Nullable Object submitting() {
        if (OPEN.get() == 0) {
            return null;
        }
        Pauser pauser = current();
        return pauser == null ? null : pauser.owner;
    }

    /**
     * Where a task submitted under {@link #submitting} starts to run: the task takes pauses of its
     * own, under the next slot, until {@link #taskEnded}, which a {@code finally} must call.
     *
     * @param round what {@link #submitting} returned for the task
     * @return what to hand {@link #taskEnded}
     */
    public static @Nullable Object taskStarting(@Nullable Object round) {
        if (!(round instanceof Perturbation owner) || owner.closed.get()) {
            return null;
        }
        Pauser outer = CURRENT.get();
        CURRENT.set(owner.adopt());
        return outer == null ? NONE : outer;
    }

    /**
     * Ends a task {@link #taskStarting} adopted: the running thread gets back the pauses it had.
     *
     * @param before what {@link #taskStarting} returned
     */
    public static void taskEnded(@Nullable Object before) {
        if (before == NONE) {
            CURRENT.remove();
        } else if (before instanceof Pauser outer) {
            CURRENT.set(outer);
        }
    }

    /** {@return whether {@code thread} was started in a round and has not reached a window yet} For tests. */
    static boolean adoptionPending(Thread thread) {
        return ADOPTED.containsKey(thread);
    }

    /** {@return whether the calling thread has pauses, after dropping those of a closed round} For tests. */
    static boolean hasPauses() {
        return current() != null;
    }

    /**
     * {@return the calling thread's pauses} A thread a round adopted gets its own at its first
     * call, and drops them once that round has closed, so a thread that outlives its round, such as
     * a pool's, never pauses in a later one.
     */
    private static @Nullable Pauser current() {
        Pauser pauser = CURRENT.get();
        if (pauser != null) {
            if (!pauser.adopted || !pauser.owner.closed.get()) {
                return pauser;
            }
            CURRENT.remove();
            return null;
        }
        if (ADOPTED.isEmpty()) {
            return null;
        }
        Perturbation round = ADOPTED.remove(Thread.currentThread());
        if (round == null || round.closed.get()) {
            return null;
        }
        pauser = round.adopt();
        CURRENT.set(pauser);
        return pauser;
    }

    /** Ends the calling worker's body execution and records how many windows it met. */
    public void leave() {
        Pauser pauser = CURRENT.get();
        CURRENT.remove();
        if (pauser != null) {
            finished.incrementAndGet();
            if (pauser.slot < workers()) {
                windows.set(pauser.slot, pauser.window);
                windows.set(sharedCount(pauser.slot), pauser.sharedWindow);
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
        Pauser pauser = current();
        if (pauser != null) {
            pauser.access(System.identityHashCode(owner), field.hashCode(), write);
        }
    }

    /**
     * A woven map call on the calling thread, before the call runs: a write of a key this thread
     * read in that map since its last write of it is a window, like a field's (#2072).
     *
     * @param map   the receiver of the woven call; its identity, not its contents, names the window
     * @param key   the key, or {@code null}
     * @param write whether the call stores or removes the key
     */
    public static void key(Object map, @Nullable Object key, boolean write) {
        if (OPEN.get() == 0) {
            return;
        }
        Pauser pauser = current();
        if (pauser != null) {
            pauser.access(System.identityHashCode(map), keyHash(map, key), write);
        }
    }

    /**
     * {@return a hash naming {@code key}} Its {@code hashCode()} for a JDK value type ({@code String},
     * a boxed primitive, {@code UUID}), so a key built twice, like a boxed {@code Long} above 127, is
     * one key in any map; its identity for any other key, and for every key of an
     * {@code IdentityHashMap}. A key class of the program's own is never asked: its
     * {@code hashCode()} could throw from the hook, or be woven and record reads the program never
     * made, and a map may never call it (a sorted map, or a JDK wrapper around one).
     */
    private static int keyHash(Object map, @Nullable Object key) {
        if (key == null) {
            return 0;
        }
        Class<?> type = key.getClass();
        boolean value = type == String.class || type == Long.class || type == Integer.class
                || type == Short.class || type == Byte.class || type == Character.class
                || type == Boolean.class || type == java.util.UUID.class;
        return value && !(map instanceof java.util.IdentityHashMap) ? key.hashCode()
                : System.identityHashCode(key);
    }

    /** Like {@link #field(Object, String, boolean)}, with the receiver's identity hash in hand. */
    static void field(int identity, String field, boolean write) {
        if (OPEN.get() == 0) {
            return;
        }
        Pauser pauser = current();
        if (pauser != null) {
            pauser.access(identity, field.hashCode(), write);
        }
    }

    /** An explicit window, {@code AsyncTestContext.schedulePoint()}, on the calling thread. */
    public static void window() {
        if (OPEN.get() == 0) {
            return;
        }
        Pauser pauser = current();
        if (pauser != null) {
            pauser.window(true);
        }
    }

    /**
     * Pauses the calling thread for up to {@code nanos}, unless another thread is pausing already.
     * Ends early once {@code others} workers have left their body, or the round closes.
     */
    private void pause(long nanos, int others, boolean adopted) {
        // A spent budget is refused before the flag, so a refused adoptee never makes a worker skip.
        if ((adopted && adoptedPauses.get() >= budget()) || !pausing.compareAndSet(false, true)) {
            return;
        }
        try {
            // Charged once the pause is this thread's: one skipped because another thread was
            // pausing costs the budget nothing.
            if (adopted) {
                if (adoptedPauses.incrementAndGet() > budget()) {
                    return;
                }
                adoptedPausesTaken.incrementAndGet();
            }
            long deadline = System.nanoTime() + nanos;
            long left = nanos;
            // Counting the workers that left, not those inside: a worker still waking from the
            // start barrier has not entered yet, and the pause exists to wait for it.
            while (left > 0 && finished.get() < others && !closed.get()) {
                LockSupport.parkNanos(Math.min(left, POLL_NANOS));
                left = deadline - System.nanoTime();
            }
        } finally {
            pausing.set(false);
        }
    }

    /** One thread's drawn windows for one body execution or task; touched only by that thread. */
    private static final class Pauser {
        final Perturbation owner;
        final int slot;
        final int[] at;
        /** Which of the shared windows to pause in, or {@code -1} for none (#2074). */
        int atShared;
        final SplittableRandom random;
        /** Whether a thread or task the round adopted, rather than a worker. */
        final boolean adopted;
        /** For an adoption, its entry in the record of recent adoptees. */
        final int record;
        /** Fields and map keys read and not yet written, as identity and name hash; 0 is a free slot. */
        final long[] reads = new long[TRACKED_READS];
        int nextRead;
        int next;
        int window;
        /** Windows met so far that another thread has reached too, or the test marked. */
        int sharedWindow;
        /** Windows the draw chose to pause in so far, whether or not another thread was pausing. */
        int chosen;

        Pauser(Perturbation owner, int slot, int[] at, int atShared, SplittableRandom random, int record) {
            this.owner = owner;
            this.slot = slot;
            this.at = at;
            this.atShared = atShared;
            this.random = random;
            this.adopted = record >= 0;
            this.record = record;
        }

        /** A read or write of one field of one object, or of one key of one map, as two hashes. */
        void access(int identity, int name, boolean write) {
            long key = (long) identity << 32 | (name & 0xFFFF_FFFFL);
            if (key == 0L) {
                key = 1L; // 0 marks a free slot; any other value keeps keys h and h ^ 1 apart
            }
            for (int i = 0; i < reads.length; i++) {
                if (reads[i] == key) {
                    if (write) {
                        reads[i] = 0L;
                        window(owner.reachedByMany(key, slot));
                    }
                    return;
                }
            }
            if (!write) {
                reads[nextRead] = key;
                nextRead = (nextRead + 1) % reads.length;
            }
        }

        /** Keeps one of the drawn pauses, chosen at random, and drops the others. */
        void keepOne() {
            int kept = at[random.nextInt(at.length)];
            if (kept < 0) { // the one drawn over the shared windows
                next = at.length;
            } else {
                atShared = -1;
                at[at.length - 1] = kept;
                next = at.length - 1;
            }
        }

        /** Drops every drawn pause. */
        void keepNone() {
            atShared = -1;
            next = at.length;
        }

        void window(boolean shared) {
            int here = window;
            window++;
            boolean pause = false;
            while (next < at.length && at[next] <= here) {
                pause |= at[next] == here;
                next++;
            }
            if (shared) {
                pause |= sharedWindow == atShared;
                sharedWindow++;
            }
            if (adopted) {
                owner.windows.set(record, window);
                owner.windows.set(owner.adoptedSharedCount(record), sharedWindow);
            }
            // Adopted threads and tasks share a budget per round, so handing out a thousand tasks
            // does not add a thousand pauses to one body.
            if (pause) {
                chosen++;
                // A worker waits for the other workers; an adopted thread, for all of them.
                int workers = owner.workers();
                owner.pause(random.nextLong(MIN_PAUSE_NANOS, MAX_PAUSE_NANOS + 1), adopted ? workers : workers - 1,
                        adopted);
            }
        }
    }
}
