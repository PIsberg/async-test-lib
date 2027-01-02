package se.deversity.asynctest.telemetry;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.diagnostics.IdentityMap;
import se.deversity.asynctest.diagnostics.SiteCapture;
import se.deversity.vibetags.annotations.AICore;

import java.lang.management.LockInfo;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One round's controlled schedule: the round's workers run one at a time, and the one that runs
 * next is chosen only at a scheduling point, from the round's replay seed alone. Same seed, same
 * points, same order; that is what makes a seed replay an interleaving.
 *
 * <p>The choice is PCT's (Burckhardt, Kothari, Musuvathi, Nagarakatte, ASPLOS 2010). Each worker
 * gets a distinct random priority, and the highest-priority worker that is ready runs. At
 * depth - 1 random steps (the test's {@code scheduleDepth}, {@link #DEPTH} by default) the worker
 * running drops below every initial priority, which is what lets a lower one in between two of its
 * accesses. PCT draws those steps from the total number of steps, which a round only knows once it
 * is over, so the bound is drawn from the seed too, between 4 and 4,096 on a log scale: rounds with a few points and rounds with thousands
 * both get change points that land.
 *
 * <p>The schedule knows which worker holds which exclusive lock (#1022). Entering a monitor or taking
 * a {@code ReentrantLock} is a point that names the lock ({@link #acquiring}); a worker granted the
 * round with such a step pending is recorded as its holder, {@link #released} drops the hold, and
 * {@link #acquired} records one taken without waiting ({@code tryLock}, a {@code synchronized}
 * method's monitor). {@link #grant()} passes over a ready worker whose pending lock another worker
 * holds, so a worker paused inside a critical section is not handed a peer that would only block on
 * it. When every ready worker waits on a lock another holds, that is a real deadlock, and the round
 * is handed out anyway so it happens and is reported.
 *
 * <p>Threads the body starts join the round too (#1024). A woven {@code Thread.start} adopts the
 * child into the starting worker's round under the next slot ({@link #starting}), which the
 * schedule assigns in the order the starts happen, so the seed decides the child's priority as it
 * does a worker's. The child joins at its first scheduling point: it touches nothing woven before
 * then, since every woven access is a point. An untimed {@code join} on a child is a point that
 * waits for it ({@link #joining}), not a block outside the schedule, and a child whose thread has
 * ended is done rather than escaped.
 *
 * <p>A worker waiting at {@code AsyncTestContext.rendezvous()} steps outside the round instead of
 * blocking in it (#1021): {@link #stepOutside} hands the turn on without counting an escape, and
 * {@link #rejoin} brings the worker back as ready once the rendezvous releases it. No grant is made
 * while a worker is outside on its way back, or when the last worker steps out, so the order the
 * rendezvous happens to release the workers in never decides who runs next.
 *
 * <p>A worker can still stop running without reaching a point: it blocks on something the schedule
 * does not track, sleeps, waits on a future, or computes for longer than {@link #STALL_NANOS}. The waiting workers
 * notice, mark it escaped and hand the round to the next; it rejoins at its next point. That keeps
 * a round live, but an escaped worker runs alongside the next one until then, so the round is no
 * longer guaranteed to replay. A wait in the library's own records is not one (#2370). Each escape is counted, and {@link Summary#escapes()} is how the
 * runner knows whether a seed it prints replays exactly, together with {@link Summary#outside()}, the
 * work on a thread the round does not control, started in it ({@link #workStarting}) or left over from an earlier round.
 *
 * <p>Points come from the agent's field-access hooks, from every hook that replaces a collection,
 * concurrency-utility, shared-instance or atomic call (#1023, kept true by the agent module's
 * {@code SubstitutionHooksArePointsTest}), and from {@code AsyncTestContext.schedulePoint()}. A point costs one volatile read on a thread outside a
 * controlled round, so the hooks can call it unconditionally. The scheduler's own lock is never
 * woven: the agent does not instrument this library.
 *
 * <p>Internal: public because the runner and {@code AsyncTestContext} are in other packages.
 *
 * @since 1.13.2
 */
@AICore(
    sensitivity = "High",
    note = "A seed replays a round only while every decision of who runs next depends on state changed at scheduling points: statuses, priorities, the step count, and the lock holds and pending acquisitions grant() consults (#1022). grant() reads no clock and no thread state; only watch() may, and the look at what escaped workers still hold (#2220), whose round no longer replays anyway; each decision watch() makes is counted as an escape, which tells the runner the seed no longer replays, except the two whose outcome the holds and statuses alone decide (an ended child; a worker blocked entering a monitor a paused peer holds, #2112). grant() must keep handing the round out when every ready worker waits on a held lock, counted as a fallback, or correct wait/notify code stalls (ControlledScheduleLockTest). A grant() that read time or thread state, or an escape left uncounted, still passes every run and makes the printed replay line a false promise. The full rules (stale holds, adopted threads and tasks, rendezvous, interrupts, closed rounds; #1021 to #1495) are in docs/architecture/controlled-schedule.md."
)
public final class ControlledSchedule {

    /** PCT's bug depth when the test sets none: {@code DEPTH - 1} priority change points per round. */
    public static final int DEPTH = 3;

    /** How often a waiting worker checks whether the running one has stopped running. */
    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

    /** How long a running worker may go without reaching a point before it counts as escaped. */
    static final long STALL_NANOS = TimeUnit.MILLISECONDS.toNanos(500);

    /**
     * Consecutive steps after which a worker that keeps being chosen drops to the lowest priority.
     * Without it a worker spinning on a flag only a lower-priority worker can set would win every
     * step, PCT's known livelock.
     */
    static final int SPIN_LIMIT = 1_000;

    /** Controlled rounds open in this JVM: zero keeps {@link #point()} to one volatile read. */
    private static final AtomicInteger OPEN = new AtomicInteger();

    /** The calling thread's place in the round it joined, between {@link #enter} and {@link #leave}. */
    private static final ThreadLocal<Worker> CURRENT = new ThreadLocal<>();

    /**
     * {@return the calling thread's worker, or {@code null} when it has none or its round has closed}
     * A thread adopted into a round never calls {@link #leave}, so a pool thread a woven thread
     * factory built in one round still carried that round's worker into the next: its
     * taskStarting took it for a thread already in a round, a caller-runs one, marked the new task
     * done at once and ran it uncontrolled, while the round reported no escape (#1495). A worker of a
     * closed round is cleared here, so every entry point sees the thread as outside any round.
     */
    private static @Nullable Worker current() {
        Worker worker = CURRENT.get();
        if (worker != null && worker.schedule.closed) {
            CURRENT.remove();
            return null;
        }
        return worker;
    }

    /** Threads started by a controlled round's workers, before their first point: thread to round. */
    private static final Map<Thread, Adoption> ADOPTED = new IdentityMap<>();

    private record Adoption(ControlledSchedule schedule, int slot) {}

    /** The open round of each run, by the run itself, for {@link #workStarting} and {@link #countLeftOver}. */
    private static final Map<Object, ControlledSchedule> ROUNDS = new ConcurrentHashMap<>();

    /** A lock {@code slot} held {@code holds} times before a wait that released it. */
    private record LetGo(int slot, Object held, int holds) {}

    /** OUTSIDE: waiting in a wait the library runs, such as a rendezvous, and not escaped (#1021). */
    enum Status { ABSENT, READY, RUNNING, ESCAPED, OUTSIDE, DONE }

    private static final class Worker {
        final ControlledSchedule schedule;
        final int slot;
        final Thread thread;
        /** In this class's own code, where waiting is the scheduler's and not a blocked body. */
        volatile boolean inside;
        /** Interrupted while waiting for a turn: runs uncontrolled for the rest of the body. */
        boolean free;

        Worker(ControlledSchedule schedule, int slot, Thread thread) {
            this.schedule = schedule;
            this.slot = slot;
            this.thread = thread;
        }
    }

    /**
     * What one round's schedule did.
     *
     * @param seed     the round's replay seed
     * @param steps    scheduling points the workers reached while running
     * @param switches times the round changed hands
     * @param escapes  times a worker stopped running without reaching a point; zero, with nothing
     *                 outside, means the seed replays this round's interleaving exactly
     * @param fallbacks times the round went to a worker waiting on a lock the schedule saw held,
     *                 because every ready worker was (#1048); the schedule's record may be stale,
     *                 or the body deadlocked
     * @param outside  times work of the run was seen on a thread this round does not control while it
     *                 was open: a scheduled, batch, completion-service or fork/join task or a stage of
     *                 a future that started (#2297), work an earlier round left over that reached a
     *                 woven call (#2308), or a task of an executor the agent does not know that did
     *                 (#2313). Not zero, the seed need not replay the round either
     * @param atMonitors how many of the escapes came where the JVM chose who enters a {@code synchronized}
     *                 method, which the agent option {@code synchronizedMethods=true} leaves to the seed (#2113)
     * @param stranger the name of a thread that reached a woven call while the round was open and that nothing connects to
     *                 the run, {@code null} for none (#2321). It may be any thread of the program, so the seed is still taken
     *                 to replay the round, or one the body gave work in a way nobody saw
     */
    public record Summary(long seed, long steps, int switches, int escapes, int fallbacks, int outside, int atMonitors,
                          @Nullable String stranger) {

        /**
         * A summary that does not say where its escapes came from and names no stranger, the shape before #2113.
         *
         * @param seed      the round's replay seed
         * @param steps     scheduling points the workers reached while running
         * @param switches  times the round changed hands
         * @param escapes   times a worker stopped running without reaching a point
         * @param fallbacks times the round went to a worker waiting on a lock the schedule saw held
         * @param outside   times work of the run was seen on a thread this round does not control
         */
        public Summary(long seed, long steps, int switches, int escapes, int fallbacks, int outside) {
            this(seed, steps, switches, escapes, fallbacks, outside, 0, null);
        }

        /**
         * A summary with nothing started outside, the shape before #2297.
         *
         * @param seed      the round's replay seed
         * @param steps     scheduling points the workers reached while running
         * @param switches  times the round changed hands
         * @param escapes   times a worker stopped running without reaching a point
         * @param fallbacks times the round went to a worker waiting on a lock the schedule saw held
         */
        public Summary(long seed, long steps, int switches, int escapes, int fallbacks) {
            this(seed, steps, switches, escapes, fallbacks, 0, 0, null);
        }

        /**
         * A summary with no fallbacks, the shape before #1048.
         *
         * @param seed     the round's replay seed
         * @param steps    scheduling points the workers reached while running
         * @param switches times the round changed hands
         * @param escapes  times a worker stopped running without reaching a point
         */
        public Summary(long seed, long steps, int switches, int escapes) {
            this(seed, steps, switches, escapes, 0, 0, 0, null);
        }
    }

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition turn = lock.newCondition();
    private final long seed;
    /** The runner's workers: the round starts once this many have joined. */
    private final int workers;
    /** Slots in use: the workers, then each adopted child in the order it was started. */
    private int count;
    private @Nullable Worker[] slots;
    private Status[] status;
    private int[] priority;
    /** The exclusive lock each worker's pending step acquires, or {@code null}. */
    private @Nullable Object[] pending;
    /** The child slot each worker's pending step joins, or -1. */
    private int[] joining;
    /** The thread of each adopted child, so a child that ends before its first point is seen. */
    private @Nullable Thread[] children;
    /**
     * The monitor each worker was found blocked entering while a paused peer held it, or
     * {@code null} (#2112). Set by watch(); the worker is ready but cannot run until the holder's
     * release hands the monitor over, which clears its pending entry, and stays set until the
     * worker's woven entry call says it got the monitor.
     */
    private @Nullable Object[] monitorWait;
    /** The stack each monitor waiter was found blocked with, to tell its own entry call apart. */
    private @Nullable StackTraceElement[][] blockedFrames;
    /** Exclusive locks the round's workers hold: lock to {holding slot, hold count}. */
    // Declared as IdentityHashMap so no reader takes it for an equals map (Error Prone IdentityHashMapUsage).
    @SuppressWarnings("PMD.LooseCoupling")
    private final IdentityHashMap<Object, int[]> owners = new IdentityHashMap<>();
    /** Holds an escaped worker let go in a wait no woven call reported, until it is back (#2220). */
    private final List<LetGo> letGo = new ArrayList<>();
    /** When {@link #dropHoldsWaitingWorkersLetGo} last looked. */
    private long lastHoldCheck = System.nanoTime();
    private final int depth;
    private final long[] changePoints;
    private int nextChange;
    private int lowest;
    private int arrived;
    private boolean started;
    private int running = -1;
    private boolean acknowledged;
    private long acknowledgedAt;
    /**
     * The lock the last grant recorded a hold of for the worker it picked, its pending acquire, or
     * {@code null}: given back when that worker is interrupted before it takes the turn (#1495).
     * Bookkeeping only; no grant reads it.
     */
    private @Nullable Object grantedHold;
    private long lastProgress = System.nanoTime();
    private int last = -1;
    private int streak;
    private long steps;
    private final Turns turns = new Turns();
    private int escapes;
    /** How many of the escapes came of the JVM choosing who enters a {@code synchronized} method (#2113). Read by no grant. */
    private int atMonitors;
    private int fallbacks;
    /** What was seen at work beside the round. No grant reads it. */
    final OutsideWork beside = new OutsideWork();
    /** The run this is a round of, as {@link #open(int, long, int, Object)} was told, or {@code null}. */
    private @Nullable Object run;
    /** Volatile: {@link #current} reads it outside the lock, on any thread. */
    private volatile boolean closed;
    /**
     * Every worker stepped outside, so the rendezvous released them, and not all are back yet: no
     * grant is made until the last is, or the order the OS wakes them in decides who runs next.
     * Until then, a worker waiting outside holds up nothing, since its peers need turns to reach the
     * rendezvous (#1495). Lock held.
     */
    private boolean returning;

    private ControlledSchedule(int workers, long seed, int depth) {
        this.seed = seed;
        this.depth = depth;
        this.workers = workers;
        this.count = workers;
        this.slots = new Worker[workers];
        this.status = new Status[workers];
        Arrays.fill(status, Status.ABSENT);
        this.pending = new Object[workers];
        this.joining = new int[workers];
        Arrays.fill(joining, -1);
        this.children = new Thread[workers];
        this.monitorWait = new Object[workers];
        this.blockedFrames = new StackTraceElement[workers][];
        SplittableRandom random = new SplittableRandom(seed ^ 0x5DEECE66DL);
        int[] order = new int[workers];
        for (int i = 0; i < workers; i++) {
            order[i] = i;
        }
        for (int i = workers - 1; i > 0; i--) {
            int j = random.nextInt(i + 1);
            int swap = order[i];
            order[i] = order[j];
            order[j] = swap;
        }
        this.priority = new int[workers];
        for (int i = 0; i < workers; i++) {
            priority[i] = depth + order[i];
        }
        int exponent = 2 + random.nextInt(11);
        long bound = 1L << exponent;
        this.changePoints = new long[depth - 1];
        for (int i = 0; i < changePoints.length; i++) {
            changePoints[i] = 1 + random.nextLong(bound);
        }
        Arrays.sort(changePoints);
    }

    /**
     * Opens the schedule for one round; the runner closes it with {@link #close()} once the round
     * is over, whatever happened in it.
     *
     * @param workers the round's worker count
     * @param seed    the round's replay seed, the only input the order depends on
     * @return the round's schedule
     */
    public static ControlledSchedule open(int workers, long seed) {
        return open(workers, seed, DEPTH);
    }

    /**
     * Opens the schedule for one round at a depth of the test's own (#2111).
     *
     * @param workers the round's worker count
     * @param seed    the round's replay seed
     * @param depth   PCT's bug depth; the round drops a priority {@code depth - 1} times. The order
     *                depends on the seed and the depth together
     * @return the round's schedule
     * @since 1.17.0
     */
    public static ControlledSchedule open(int workers, long seed, int depth) {
        if (workers < 1) {
            throw new IllegalArgumentException("workers must be positive, was " + workers);
        }
        if (depth < 1) {
            throw new IllegalArgumentException("depth must be positive, was " + depth);
        }
        ControlledSchedule schedule = new ControlledSchedule(workers, seed, depth);
        OPEN.incrementAndGet();
        return schedule;
    }

    /**
     * Opens the schedule for one round of a run whose work is reported to {@link #workStarting}.
     *
     * @param workers the round's worker count
     * @param seed    the round's replay seed
     * @param depth   PCT's bug depth
     * @param run     what the run's work names it by; it has one round open at a time
     * @return the round's schedule
     * @since 1.17.0
     */
    public static ControlledSchedule open(int workers, long seed, int depth, Object run) {
        ControlledSchedule schedule = open(workers, seed, depth);
        schedule.run = run;
        schedule.beside.unwrapped = UnwrappedTasks.of(run);
        ROUNDS.put(run, schedule);
        return schedule;
    }

    /**
     * Counts work of {@code run} that starts on a thread the run's open round does not control: a task
     * a scheduler, a batch, a completion service or a fork/join pool runs, or a stage of a future. It
     * interleaves with the workers as the machine has it, so the seed need not replay the round,
     * although no worker escaped (#2297). Counted where it starts, not where it is handed over: a
     * timeout that never fires costs a round nothing. Work a worker or an adopted task runs itself
     * is part of that one's turn, and a thread the round adopted joins it at its first point.
     *
     * @param run what {@link #open(int, long, int, Object)} was told
     */
    public static void workStarting(Object run) {
        if (OPEN.get() == 0) {
            return;
        }
        ControlledSchedule round = ROUNDS.get(run);
        if (round == null || ADOPTED.containsKey(Thread.currentThread())) {
            return;
        }
        Worker worker = current();
        if (worker != null && worker.schedule == round) { // NOPMD CompareObjectsWithEquals - identity
            return;
        }
        round.beside.count();
    }

    /**
     * Counts work left over from an earlier round of the run whose round is open, a task, a stage or a
     * thread that outlived the round it started in, once a round (#2308). Counted at its first woven
     * call in the round and not when the round opens: a task that ends its round with a
     * {@code countDown()} is under way for a moment longer, and touches nothing more. The calling
     * thread is in no round.
     */
    private static void countLeftOver() {
        Object run = AsyncTestContext.runWorkedFor();
        if (run == null) {
            OutsideWork.countUnwrapped(ROUNDS.values());
            return;
        }
        ControlledSchedule round = ROUNDS.get(run);
        if (round != null && !round.beside.hasCountedThisThread()) {
            round.beside.count();
        }
    }

    /** {@return the run whose open round the calling thread is a worker of, {@code null} for none} */
    static @Nullable Object runOfTheCallingWorker() {
        Worker worker = OPEN.get() == 0 ? null : current();
        return worker == null ? null : worker.schedule.run;
    }

    /**
     * A scheduling point: the running worker may hand the round to another here. Returns at once on
     * a thread that is not a worker of a controlled round.
     */
    public static void point() {
        if (OPEN.get() == 0) {
            return;
        }
        Worker worker = current();
        if (worker == null) {
            joinIfAdopted();
            return;
        }
        if (worker.inside || worker.free) {
            return;
        }
        worker.schedule.step(worker, null);
    }

    /**
     * Steps the calling worker out of the round for a wait the library runs itself, a rendezvous:
     * the turn goes on to another worker without the wait counting as an escape. Pair with
     * {@link #rejoin} in a {@code finally}.
     *
     * @return whether the worker stepped out, and so must rejoin
     */
    public static boolean stepOutside() {
        if (OPEN.get() == 0) {
            return false;
        }
        Worker worker = current();
        if (worker == null || worker.inside || worker.free) {
            return false;
        }
        worker.schedule.goOutside(worker);
        return true;
    }

    /** Brings a worker that {@link #stepOutside stepped outside} back, and waits for its turn. */
    public static void rejoin() {
        Worker worker = current();
        if (worker == null || worker.inside || worker.free) {
            return;
        }
        worker.schedule.comeBack(worker);
    }

    /** A child's first point: it joins its round and waits for a turn like any worker. */
    private static void joinIfAdopted() {
        joinIfAdopted(null);
    }

    /**
     * The calling thread's worker, after joining its round when the thread is an adopted child not
     * in it yet. A child joins at its first woven call, whichever it is, and the call then does its
     * own work as for any worker: returning after the join sent a join or a get to wait outside the
     * schedule (#1495).
     */
    private static @Nullable Worker joinedWorker() {
        Worker worker = current();
        if (worker == null) {
            joinIfAdopted();
            worker = current();
        }
        return worker == null || worker.inside || worker.free ? null : worker;
    }

    /**
     * A child's first woven call: it joins its round and waits for a turn like any worker, holding
     * {@code held} when the call is the entry of a monitor or lock it already took. The caller then
     * does the call's own work, as a worker would. Any other thread's may be that of work an earlier
     * round left over.
     */
    private static void joinIfAdopted(@Nullable Object held) {
        Adoption adoption = ADOPTED.remove(Thread.currentThread());
        if (adoption == null) {
            countLeftOver();
        } else {
            adoption.schedule().join(adoption.slot(), held);
        }
    }

    /**
     * Adopts {@code child}, about to be started by the calling worker, into the worker's round
     * under the next slot. Not a point, except for an adopted child not yet in its round, which
     * joins here first. Does nothing outside a controlled round.
     *
     * @param child the thread about to start
     */
    public static void starting(Thread child) {
        if (OPEN.get() == 0) {
            return;
        }
        // A child whose first woven call starts a grandchild joins first, so the grandchild is
        // adopted rather than left to run beside it uncontrolled (#1495).
        Worker worker = joinedWorker();
        if (worker == null) {
            return;
        }
        worker.schedule.adopt(worker, child);
    }

    /**
     * Adopts a task the calling worker is handing to an executor into its round under the next
     * slot, as {@link #starting} adopts a thread (#1049). Not a point. Pass what it returns to
     * {@link #taskStarting} where the task begins to run, and to {@link #awaitingTask} before a
     * wait for its result.
     *
     * @return the adoption, or {@code null} outside a controlled round
     */
    public static @Nullable Object submitting() {
        if (OPEN.get() == 0) {
            return null;
        }
        Worker worker = current();
        if (worker == null || worker.inside || worker.free) {
            return null;
        }
        return worker.schedule.adoptTask(worker);
    }

    /**
     * Joins the adopted task's round on the thread that runs it, and waits for the task's turn. A
     * task run on a thread already in a round, such as the submitter under a caller-runs policy,
     * runs inline as part of that thread's turn, and its slot is done at once. Pair with
     * {@link #taskEnded} in a {@code finally}.
     *
     * @param adoption what {@link #submitting} returned for the task, or {@code null}
     * @return what to hand {@link #taskEnded}
     */
    public static @Nullable Object taskStarting(@Nullable Object adoption) {
        if (!(adoption instanceof Adoption task)) {
            return null;
        }
        if (current() != null) {
            task.schedule().taskDone(task.slot());
            return null;
        }
        // A pool thread built in woven code was adopted at its start, and reaches this before any
        // point when it starts in unwoven pool code. It runs the task as the task's slot, so its
        // own slot is done here: left ready, a grant to it waits for a thread that is busy in
        // another slot's turn, and counts that wait as an escape (#1413).
        Adoption carrier = ADOPTED.remove(Thread.currentThread());
        if (carrier != null) {
            carrier.schedule().taskDone(carrier.slot());
        }
        task.schedule().join(task.slot(), null);
        return task;
    }

    /**
     * Leaves the round the task joined in {@link #taskStarting}, so the pool thread carries
     * nothing into the next task it runs.
     *
     * @param started what {@link #taskStarting} returned
     */
    public static void taskEnded(@Nullable Object started) {
        if (started instanceof Adoption task) {
            task.schedule().leave();
        }
    }

    /**
     * Marks an adopted task that will never run as done, such as one its executor rejected, so no
     * grant waits for it to arrive.
     *
     * @param adoption what {@link #submitting} returned, or {@code null}
     */
    public static void taskAbandoned(@Nullable Object adoption) {
        if (adoption instanceof Adoption task) {
            task.schedule().taskDone(task.slot());
        }
    }

    /**
     * A scheduling point before the calling worker waits for a task's result, {@code Future.get} or
     * {@code CompletableFuture.join}: when the task was adopted into this round, the worker gets the
     * round back only once the task is done, so the wait never blocks outside the schedule. Any
     * other wait is a plain point.
     *
     * @param adoption what {@link #submitting} returned for the task behind the future, or
     *                 {@code null} when it is not known
     */
    public static void awaitingTask(@Nullable Object adoption) {
        if (OPEN.get() == 0) {
            return;
        }
        Worker worker = joinedWorker();
        if (worker == null) {
            return;
        }
        if (adoption instanceof Adoption task && task.schedule() == worker.schedule) { // NOPMD CompareObjectsWithEquals - identity
            worker.schedule.stepJoiningSlot(worker, task.slot());
        } else {
            worker.schedule.step(worker, null);
        }
    }

    /**
     * A scheduling point before the calling worker joins {@code target}: when the target is a child
     * of this round, the worker gets the round back only once the child is done, so the join never
     * blocks outside the schedule. Any other target is a plain point.
     *
     * @param target the thread about to be joined
     */
    public static void joining(Thread target) {
        if (OPEN.get() == 0) {
            return;
        }
        Worker worker = joinedWorker();
        if (worker == null) {
            return;
        }
        worker.schedule.stepJoining(worker, target);
    }

    /**
     * A scheduling point just before the calling worker takes the exclusive {@code lock}: entering
     * a monitor, or {@code ReentrantLock.lock()}. The round goes to this worker only once no other
     * worker holds the lock, unless every ready worker is waiting on one (a deadlock).
     *
     * @param lock the monitor or lock about to be taken
     */
    public static void acquiring(@Nullable Object lock) {
        if (OPEN.get() == 0) {
            return;
        }
        Worker worker = joinedWorker();
        if (worker == null) {
            return;
        }
        // A null monitor makes MONITORENTER throw; there is nothing to hold, only a point.
        worker.schedule.step(worker, lock);
    }

    /**
     * Records that the calling worker now holds {@code lock}, taken without waiting at a point: a
     * successful {@code tryLock}, or the monitor of a {@code synchronized} method it has entered.
     * An adopted child not yet in its round joins here, holding the lock, and waits for its turn.
     *
     * @param lock the monitor or lock now held
     */
    public static void acquired(Object lock) {
        if (OPEN.get() == 0) {
            return;
        }
        Worker worker = current();
        if (worker == null) {
            // An adopted child whose first woven call is the entry of a synchronized method, or a
            // tryLock, already holds the lock: it joins with the hold recorded, so no grant hands a
            // peer's acquire of it the round while the child waits for its turn (#1495).
            joinIfAdopted(lock);
            return;
        }
        if (worker.inside) {
            return;
        }
        worker.schedule.hold(worker, lock);
    }

    /**
     * Records that the calling worker is giving up one hold of {@code lock}. Not a point: the worker
     * keeps running, and the peers waiting on the lock become eligible at the next grant.
     *
     * @param lock the monitor or lock being released
     */
    public static void released(Object lock) {
        if (OPEN.get() == 0) {
            return;
        }
        Worker worker = current();
        if (worker == null || worker.inside) {
            return;
        }
        worker.schedule.release(worker, lock);
    }

    /**
     * Gives back the hold the schedule recorded for {@code lock} at {@link #acquiring} when the
     * acquire after it threw instead, as an interrupted {@code lockInterruptibly} does. Not a
     * point. A worker that point freed, interrupted while it waited for its turn, was never
     * granted and so holds nothing to give back; releasing for it took away a hold it still had
     * (#1418).
     *
     * @param lock the lock the abandoned acquire was for
     */
    public static void acquireAbandoned(Object lock) {
        if (OPEN.get() == 0) {
            return;
        }
        Worker worker = current();
        if (worker == null || worker.inside || worker.free) {
            return;
        }
        worker.schedule.release(worker, lock);
    }

    /**
     * Records that the calling worker is about to wait on {@code monitor}, which {@code wait()}
     * releases however many times it is held, and returns that count for
     * {@link #reacquiredAfterWait}. Not a point: the worker goes on into the wait (#1048).
     *
     * @param monitor the monitor being waited on
     * @return the holds the schedule recorded for the calling worker, 0 when it recorded none
     */
    public static int releasingForWait(Object monitor) {
        if (OPEN.get() == 0) {
            return 0;
        }
        Worker worker = current();
        if (worker == null || worker.inside) {
            return 0;
        }
        return worker.schedule.releaseAll(worker, monitor);
    }

    /**
     * {@return the lock {@code condition} belongs to among those the schedule records the calling
     * worker holding, or {@code null}}
     *
     * <p>For a woven {@code Condition.await}, which lets that lock go for the wait as
     * {@code Object.wait} lets a monitor go (#1048). A {@code ReentrantLock} answers
     * {@code hasWaiters} for its own conditions and throws for any other, so the owner is found
     * without weaving {@code newCondition}. Not a point.
     *
     * @param condition the condition about to be awaited
     */
    public static @Nullable Object lockOf(Condition condition) {
        if (OPEN.get() == 0) {
            return null;
        }
        Worker worker = current();
        if (worker == null || worker.inside) {
            return null;
        }
        return worker.schedule.ownerOf(worker, condition);
    }

    /**
     * Records that the calling worker holds {@code monitor} again, {@code holds} times, after a
     * wait {@link #releasingForWait} recorded. Not a point.
     *
     * @param monitor the monitor waited on
     * @param holds   what {@link #releasingForWait} returned
     */
    public static void reacquiredAfterWait(Object monitor, int holds) {
        if (holds <= 0 || OPEN.get() == 0) {
            return;
        }
        Worker worker = current();
        if (worker == null || worker.inside) {
            return;
        }
        worker.schedule.restore(worker, monitor, holds);
    }

    /**
     * Joins the round as worker {@code slot} and waits for its first turn, which comes once every
     * worker has joined. Called by the worker itself, after the round's start barrier.
     *
     * @param slot the worker's slot, 0 to workers - 1; the order depends on slots, not threads
     */
    public void enter(int slot) {
        Worker worker = new Worker(this, slot, Thread.currentThread());
        CURRENT.set(worker);
        worker.inside = true;
        lock.lock();
        try {
            slots[slot] = worker;
            status[slot] = Status.READY;
            arrived++;
            if (started) {
                if (running < 0) {
                    grant();
                }
            } else if (arrived == workers) {
                started = true;
                grant();
            }
            awaitTurn(worker);
        } finally {
            lock.unlock();
            worker.inside = false;
        }
    }

    /** Leaves the round; the calling worker's body is over. Pairs with {@link #enter}. */
    public void leave() {
        Worker worker = CURRENT.get();
        if (worker == null || worker.schedule != this) { // NOPMD CompareObjectsWithEquals - identity
            return;
        }
        CURRENT.remove();
        worker.inside = true;
        lock.lock();
        try {
            endUnseenMonitorWait(worker.slot);
            takeBackLetGo(worker.slot);
            dropHoldsNotHeld(worker.slot);
            status[worker.slot] = Status.DONE;
            pending[worker.slot] = null;
            if (running == worker.slot) {
                running = -1;
                grant();
            } else {
                // Nobody holds the round: an adopted task that escaped and ends here, with a
                // worker waiting for it, is the only one left to hand it on. A task has no thread
                // for childEnded() to see end (#1413). Held back only while workers come back from
                // a rendezvous, as every other path is, not while one merely waits outside (#1530).
                grantIfIdle();
            }
        } finally {
            lock.unlock();
        }
    }

    /** Ends the round's schedule and releases any worker still waiting for a turn. Idempotent. */
    public void close() {
        lock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            turn.signalAll();
        } finally {
            lock.unlock();
        }
        ADOPTED.values().removeIf(adoption -> adoption.schedule() == this); // NOPMD - identity
        if (run != null) {
            ROUNDS.remove(run);
        }
        OPEN.decrementAndGet();
    }

    /** {@return what the round's schedule did so far} */
    public Summary summary() {
        lock.lock();
        try {
            return new Summary(seed, steps, turns.switches(), escapes, fallbacks, beside.counted(), atMonitors, beside.stranger());
        } finally {
            lock.unlock();
        }
    }

    /**
     * {@return who ran when in the round, one line for each stretch in which one thread ran alone, with where and why it
     * stopped, or {@code null} when no thread ran after another} It says what ran inside the schedule: not what an escaped
     * worker did meanwhile, nor work on other threads.
     *
     * @since 1.17.0
     */
    public @Nullable String interleaving() {
        lock.lock();
        try {
            return last < 0 ? null : turns.describe(threadOf(last), whyStopped(last), steps);
        } finally {
            lock.unlock();
        }
    }

    /** {@return the thread of {@code slot}, or {@code null} for a task that none has begun} */
    private @Nullable Thread threadOf(int slot) {
        Worker worker = slots[slot];
        return worker == null ? children[slot] : worker.thread;
    }

    private Turns.Stop whyStopped(int slot) {
        return Turns.Stop.of(status[slot], blockedOnMonitor(slot) || (pending[slot] != null && !canProceed(slot)),
                awaitsUnfinished(slot));
    }

    private void step(Worker worker, @Nullable Object acquiring) {
        worker.inside = true;
        lock.lock();
        try {
            if (closed) {
                return;
            }
            int slot = worker.slot;
            if (endUnseenMonitorWait(slot) && running == slot) {
                running = -1;
            }
            takeBackLetGo(slot);
            dropHoldsNotHeld(slot);
            pending[slot] = acquiring;
            joining[slot] = -1;
            if (running == slot) {
                steps++;
                streak++;
                while (nextChange < changePoints.length && changePoints[nextChange] <= steps) {
                    priority[slot] = depth - 1 - nextChange;
                    nextChange++;
                }
                if (streak >= SPIN_LIMIT) {
                    priority[slot] = lowest;
                    lowest--;
                    streak = 0;
                }
                status[slot] = Status.READY;
                running = -1;
                grant();
            } else {
                // Back from an escape: wait for a turn like everyone else.
                status[slot] = Status.READY;
                grantIfIdle();
            }
            awaitTurn(worker);
        } finally {
            lock.unlock();
            worker.inside = false;
        }
    }

    private void goOutside(Worker worker) {
        worker.inside = true;
        lock.lock();
        try {
            if (closed) {
                return;
            }
            int slot = worker.slot;
            endUnseenMonitorWait(slot);
            boolean wasRunning = running == slot;
            status[slot] = Status.OUTSIDE;
            pending[slot] = null;
            joining[slot] = -1;
            boolean lastOut = everyWorkerOutsideOrDone();
            if (lastOut) {
                returning = true;
            }
            if (wasRunning) {
                running = -1;
                // The last worker out grants nothing: the rendezvous is about to release everyone,
                // and the grant waits for them all to be back.
                if (!lastOut) {
                    grant();
                } else {
                    turns.stops(worker.thread, Turns.Stop.OUTSIDE, steps);
                }
            }
        } finally {
            lock.unlock();
            worker.inside = false;
        }
    }

    private void comeBack(Worker worker) {
        worker.inside = true;
        lock.lock();
        try {
            if (closed) {
                return;
            }
            status[worker.slot] = Status.READY;
            if (!anyOutside()) {
                returning = false;
                grantIfIdle();
            }
            awaitTurn(worker);
        } finally {
            lock.unlock();
            worker.inside = false;
        }
    }

    /**
     * Grants when nobody holds the round, except while the workers come back from a rendezvous
     * ({@link #returning}): the last one back grants then. Lock held.
     */
    private void grantIfIdle() {
        if (running < 0 && !returning) {
            grant();
        }
    }

    /** Lock held. */
    private boolean everyWorkerOutsideOrDone() {
        for (int i = 0; i < workers; i++) {
            if (status[i] != Status.OUTSIDE && status[i] != Status.DONE) {
                return false;
            }
        }
        return true;
    }

    /** Lock held. */
    private boolean anyOutside() {
        for (int i = 0; i < count; i++) {
            if (status[i] == Status.OUTSIDE) {
                return true;
            }
        }
        return false;
    }

    /**
     * Joins the round as adopted child {@code slot}, from the child's own thread, holding
     * {@code held} when not null: recorded before the child waits, since it already holds it.
     */
    private void join(int slot, @Nullable Object held) {
        if (slot < 0) {
            return;
        }
        Worker worker = new Worker(this, slot, Thread.currentThread());
        CURRENT.set(worker);
        worker.inside = true;
        lock.lock();
        try {
            if (closed) {
                return;
            }
            slots[slot] = worker;
            if (held != null) {
                displaceWaiter(slot, held);
                take(slot, held);
            }
            // Adopted as ready, the child may already hold the turn (granted before it arrived) or
            // still wait for one; only a child escaped before arriving rejoins like a worker.
            if (status[slot] == Status.ESCAPED) {
                status[slot] = Status.READY;
                grantIfIdle();
            }
            awaitTurn(worker);
        } finally {
            lock.unlock();
            worker.inside = false;
        }
    }

    private void adopt(Worker worker, Thread child) {
        worker.inside = true;
        lock.lock();
        try {
            if (closed) {
                return;
            }
            int slot = count;
            grow(slot + 1);
            count = slot + 1;
            children[slot] = child;
            // A rank among the slots already in the round, drawn from the seed and the slot, which
            // the order of the starts decides: PCT's random priority, given later. The ranks above
            // it move up one, so the unlowered priorities stay depth, depth + 1, ... with no tie,
            // and a lowered priority (below depth) stays below every rank.
            int rank = new SplittableRandom(seed ^ (0x9E3779B97F4A7C15L * (slot + 1))).nextInt(slot + 1);
            for (int i = 0; i < slot; i++) {
                if (priority[i] >= depth + rank) {
                    priority[i]++;
                }
            }
            priority[slot] = depth + rank;
            // A candidate from the start, so who runs next never depends on how long the OS takes
            // to start the thread: a child granted before it arrives is waited for.
            status[slot] = Status.READY;
            ADOPTED.put(child, new Adoption(this, slot));
        } finally {
            lock.unlock();
            worker.inside = false;
        }
    }

    /**
     * Adopts a task under the next slot, as {@link #adopt} does a thread, with no thread to watch:
     * the task's thread is only known when it starts. Ready from the start, so a grant never
     * depends on when the executor runs it.
     */
    private Adoption adoptTask(Worker worker) {
        worker.inside = true;
        lock.lock();
        try {
            int slot = count;
            if (closed) {
                return new Adoption(this, -1);
            }
            grow(slot + 1);
            count = slot + 1;
            children[slot] = null;
            int rank = new SplittableRandom(seed ^ (0x9E3779B97F4A7C15L * (slot + 1))).nextInt(slot + 1);
            for (int i = 0; i < slot; i++) {
                if (priority[i] >= depth + rank) {
                    priority[i]++;
                }
            }
            priority[slot] = depth + rank;
            status[slot] = Status.READY;
            return new Adoption(this, slot);
        } finally {
            lock.unlock();
            worker.inside = false;
        }
    }

    /** Marks adopted slot {@code slot} done without it joining: run inline, or never to run. */
    private void taskDone(int slot) {
        if (slot < 0) {
            return;
        }
        lock.lock();
        try {
            if (status[slot] == Status.DONE) {
                return;
            }
            status[slot] = Status.DONE;
            pending[slot] = null;
            if (running == slot) {
                running = -1;
                grant();
            } else {
                // The task's executor decides when this runs: while the workers come back from a
                // rendezvous, a grant would go to whoever is back already (#1495).
                grantIfIdle();
            }
        } finally {
            lock.unlock();
        }
    }

    private void stepJoining(Worker worker, Thread target) {
        int child = -1;
        lock.lock();
        try {
            for (int i = workers; i < count; i++) {
                if (target.equals(children[i])) { // Thread keeps Object.equals: identity
                    child = i;
                }
            }
        } finally {
            lock.unlock();
        }
        stepJoiningSlot(worker, child);
    }

    /** The point before waiting for adopted slot {@code child}, a thread or a task; -1 for none. */
    private void stepJoiningSlot(Worker worker, int child) {
        step(worker, null);
        if (child < 0) {
            return;
        }
        // The point above may have handed the round on; now wait until the child is done.
        worker.inside = true;
        lock.lock();
        try {
            // A worker the point freed (interrupted) or counted escaped does not hold the round,
            // so it has none to give up: taking it back here would revoke the turn of whoever
            // does hold it and wait again on an interrupt that already ended one wait (#1413).
            if (closed || status[child] == Status.DONE || worker.free || running != worker.slot) {
                return;
            }
            int slot = worker.slot;
            status[slot] = Status.READY;
            joining[slot] = child;
            running = -1;
            grant();
            awaitTurn(worker);
            if (running == slot && status[child] == Status.ESCAPED) {
                // Released because what it waits for escaped (#1495): the real join or get it goes
                // on to waits outside the schedule for something the schedule no longer sees, so
                // it follows it out, free, rather than hold the round while it waits. Not a second
                // escape: the round already counted the one that ended the replay.
                worker.free = true;
                status[slot] = Status.ESCAPED;
                running = -1;
                grant();
            }
        } finally {
            lock.unlock();
            worker.inside = false;
        }
    }

    /** Makes room for {@code size} slots. Lock held. */
    private void grow(int size) {
        if (size <= slots.length) {
            return;
        }
        int from = slots.length;
        int capacity = Math.max(size, from * 2);
        slots = Arrays.copyOf(slots, capacity);
        status = Arrays.copyOf(status, capacity);
        Arrays.fill(status, from, capacity, Status.ABSENT);
        priority = Arrays.copyOf(priority, capacity);
        pending = Arrays.copyOf(pending, capacity);
        joining = Arrays.copyOf(joining, capacity);
        Arrays.fill(joining, from, capacity, -1);
        children = Arrays.copyOf(children, capacity);
        monitorWait = Arrays.copyOf(monitorWait, capacity);
        blockedFrames = Arrays.copyOf(blockedFrames, capacity);
    }

    /**
     * Marks done every adopted child that is not running and whose thread has ended, so a worker
     * joining it is not left waiting. Run by a waiting worker, lock held. Not an escape: an ended
     * child changes no state any later decision reads but its own status.
     *
     * @return whether a child was marked done
     */
    private boolean childEnded() {
        boolean ended = false;
        for (int i = workers; i < count; i++) {
            Thread child = children[i];
            if (status[i] != Status.DONE && status[i] != Status.RUNNING && child != null
                    && child.getState() == Thread.State.TERMINATED) {
                endUnseenMonitorWait(i);
                status[i] = Status.DONE;
                ADOPTED.remove(child);
                ended = true;
            }
        }
        return ended;
    }

    /**
     * Watches a child granted the round before its thread reached its first point. Lock held. It
     * ends there (done), or stops on something before it (escaped, as a worker would be), or simply
     * has not arrived yet (wait).
     */
    private void watchArriving(long now) {
        Thread child = children[running];
        if (child == null) {
            // An adopted task, whose thread is known only once it starts (#1049): its executor may
            // be busy or shut down, so a task that has not arrived within the stall bound escapes
            // like a worker that stalled, and rejoins when it does arrive.
            if (now - lastProgress > STALL_NANOS) {
                status[running] = Status.ESCAPED;
                escapes++;
                running = -1;
                grant();
            }
            return;
        }
        Thread.State state = child.getState();
        if (lock.hasQueuedThread(child)) {
            // Arriving: join() takes this lock before the child has a slot, and this watcher holds
            // it. Asked after the state, as in watch() (#1065, #1072).
            return;
        }
        if (state == Thread.State.TERMINATED) {
            status[running] = Status.DONE;
            ADOPTED.remove(child);
            running = -1;
            grant();
        } else if (state == Thread.State.BLOCKED || state == Thread.State.WAITING
                || state == Thread.State.TIMED_WAITING || now - lastProgress > STALL_NANOS) {
            status[running] = Status.ESCAPED;
            escapes++;
            running = -1;
            grant();
        }
    }

    @SuppressWarnings("ReferenceEquality") // a monitor is one object, not an equal one
    private void hold(Worker worker, Object held) {
        worker.inside = true;
        lock.lock();
        try {
            int slot = worker.slot;
            if (monitorWait[slot] == held) { // NOPMD CompareObjectsWithEquals - identity
                endMonitorWait(worker, held);
                return;
            }
            boolean unseen = escapeUnseenWaiter(slot);
            takeBackLetGo(slot);
            displaceWaiter(slot, held);
            take(slot, held);
            if (unseen) {
                grantIfIdle();                  // after the table says this worker holds it
            }
        } finally {
            lock.unlock();
            worker.inside = false;
        }
    }

    /**
     * The entry call of a worker found blocked on {@code held}: the JVM has given it the monitor.
     * Made from the method it was blocked entering, at the same depth, it is that wait's end, and
     * the worker waits here for its turn, before any of the method's code runs. Anything else means
     * code nobody wove took the monitor and ran, so it counts as an escape. Lock held.
     */
    private void endMonitorWait(Worker worker, Object held) {
        int slot = worker.slot;
        boolean sameEntry = sameEntry(blockedFrames[slot], SiteCapture.stackOf(Thread.currentThread()));
        monitorWait[slot] = null;
        blockedFrames[slot] = null;
        int[] owner = owners.get(held);
        boolean handed = owner != null && owner[0] == slot;
        if (!sameEntry || !handed) {
            // Not the entry it blocked at: a nested one, inside code nobody wove that took the
            // monitor first, so this is a second hold. Or the entry arrived before the holder's
            // release was seen, which only a release no woven call reported can do (an exception
            // out of a synchronized method): the JVM decides who holds it.
            displaceWaiter(slot, held);
            take(slot, held);
        }
        pending[slot] = null;
        if (!sameEntry || !handed) {
            // Not its own entry, or not handed the monitor: its holder let it go unseen (an
            // exception out of a synchronized method), and the JVM, not the table, chose this one.
            escapes++;
            atMonitors += sameEntry ? 1 : 0;
            status[slot] = Status.ESCAPED;
            if (running == slot) {
                running = -1;
                grantIfIdle();
            }
            return;
        }
        if (running != slot) {
            status[slot] = Status.READY;
            grantIfIdle();
        }
        awaitTurn(worker);
    }

    /**
     * Whether {@code now}, the calling thread's stack in its entry call, is the stack {@code blocked}
     * it was found blocked with: the same frames below the schedule's and the hooks' own, line
     * numbers aside in the top one, where the block and the call sit at different places.
     */
    static boolean sameEntry(StackTraceElement @Nullable [] blocked, StackTraceElement[] now) {
        if (blocked == null) {
            return false;
        }
        int from = 0;
        while (from < now.length && isHookFrame(now[from].getClassName())) {
            from++;
        }
        if (now.length - from != blocked.length || blocked.length == 0) {
            return false;
        }
        for (int i = 0; i < blocked.length; i++) {
            StackTraceElement was = blocked[i];
            StackTraceElement is = now[from + i];
            if (!was.getClassName().equals(is.getClassName())
                    || !was.getMethodName().equals(is.getMethodName())
                    || (i > 0 && was.getLineNumber() != is.getLineNumber())) {
                return false;
            }
        }
        return true;
    }

    private static boolean isHookFrame(String className) {
        return "java.lang.Thread".equals(className) || SiteCapture.class.getName().equals(className)
                || className.startsWith(ControlledSchedule.class.getName())
                || "se.deversity.asynctest.telemetry.TelemetryRegistry".equals(className);
    }

    private void release(Worker worker, Object held) {
        worker.inside = true;
        lock.lock();
        try {
            boolean unseen = escapeUnseenWaiter(worker.slot);
            takeBackLetGo(worker.slot);
            dropHold(worker.slot, held);
            if (unseen) {
                grantIfIdle();                  // after the table says it is free
            }
        } finally {
            lock.unlock();
            worker.inside = false;
        }
    }

    private @Nullable Object ownerOf(Worker worker, Condition condition) {
        worker.inside = true;
        lock.lock();
        try {
            takeBackLetGo(worker.slot);
            for (Map.Entry<Object, int[]> hold : owners.entrySet()) {
                if (hold.getValue()[0] == worker.slot && hold.getKey() instanceof ReentrantLock held
                        && held.isHeldByCurrentThread()) {
                    try {
                        held.hasWaiters(condition);
                        return held;
                    } catch (IllegalArgumentException notItsOwn) { // NOPMD - the probe
                        // another lock's condition
                    }
                }
            }
            return null;
        } finally {
            lock.unlock();
            worker.inside = false;
        }
    }

    private int releaseAll(Worker worker, Object held) {
        worker.inside = true;
        lock.lock();
        try {
            takeBackLetGo(worker.slot);
            int[] owner = owners.get(held);
            if (owner == null || owner[0] != worker.slot) {
                return 0;
            }
            owners.remove(held);
            handOver(held);
            return owner[1];
        } finally {
            lock.unlock();
            worker.inside = false;
        }
    }

    private void restore(Worker worker, Object held, int holds) {
        worker.inside = true;
        lock.lock();
        try {
            // The wait returned, so the JVM gave this worker the monitor: any other record is stale.
            displaceWaiter(worker.slot, held);
            owners.put(held, new int[] {worker.slot, holds});
        } finally {
            lock.unlock();
            worker.inside = false;
        }
    }

    /**
     * Forgets the holds the table lists for {@code slot} that its thread, the calling one, no
     * longer has: a {@code synchronized} method left by an exception passes no woven exit (#1048).
     * Asked of the worker's own thread at its own point, so the answer follows its program order
     * like an {@code acquired} or {@code released} call would. A {@code Lock} other than the two
     * exclusive kinds the table holds cannot be asked and is kept. Lock held.
     */
    private void dropHoldsNotHeld(int slot) {
        List<Object> dropped = null;
        Iterator<Map.Entry<Object, int[]>> holds = owners.entrySet().iterator();
        while (holds.hasNext()) {
            Map.Entry<Object, int[]> hold = holds.next();
            Object held = hold.getKey();
            if (hold.getValue()[0] == slot && !LockFacts.heldByCallingThread(held)) {
                holds.remove();                 // an IdentityHashMap entry is invalid after this
                if (dropped == null) {
                    dropped = new ArrayList<>();
                }
                dropped.add(held);
            }
        }
        if (dropped != null) {
            // Let go unseen, at the throw: the JVM handed it on then, to a recorded waiter or to the
            // holder entering again, whichever came first, and the table cannot say which.
            dropped.forEach(this::escapeWaitersOn);
        }
    }

    /**
     * Drops the holds escaped workers let go in a wait no woven call reported: an {@code Object.wait}
     * outside {@code includes=}, a {@code super.wait()}, the condition of a write lock (#2220). Kept, such
     * a hold withholds the lock from the peer that is to notify for as long as any other worker can run.
     * Looks only at escaped workers, whose round has already counted an escape and no longer replays, so
     * reading thread state here breaks no promise. Lock held.
     *
     * @return whether a hold was dropped
     */
    private boolean dropHoldsWaitingWorkersLetGo() {
        int from = letGo.size();
        for (int i = 0; i < count; i++) {
            Worker worker = slots[i];
            if (worker == null || status[i] != Status.ESCAPED || !holdsAny(i)) {
                continue;
            }
            Thread.State state = worker.thread.getState();
            if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) {
                collectLetGo(i, worker.thread);
            }
        }
        boolean dropped = letGo.size() > from;
        for (LetGo gone : List.copyOf(letGo.subList(from, letGo.size()))) {
            owners.remove(gone.held());
            handOver(gone.held());
        }
        return dropped;
    }

    /** Lock held. */
    private boolean holdsAny(int slot) {
        for (int[] owner : owners.values()) {
            if (owner[0] == slot) {
                return true;
            }
        }
        return false;
    }

    /** Adds to {@link #letGo} the holds of {@code slot} its waiting {@code thread} no longer has. Lock held. */
    private void collectLetGo(int slot, Thread thread) {
        // Null for a virtual thread, an adopted child's, which ThreadMXBean does not report.
        ThreadInfo info = thread.isVirtual() ? null : Monitors.THREADS.getThreadInfo(thread.threadId());
        LockInfo waitedOn = info == null ? null : info.getLockInfo();
        for (Map.Entry<Object, int[]> hold : owners.entrySet()) {
            Object held = hold.getKey();
            if (hold.getValue()[0] == slot && (held instanceof Lock ? LockFacts.isFree(held) : LockFacts.isMonitor(held, waitedOn))) {
                letGo.add(new LetGo(slot, held, hold.getValue()[1]));
            }
        }
    }

    /**
     * Records again the holds {@link #dropHoldsWaitingWorkersLetGo} dropped for {@code slot}, whose thread,
     * the calling one, is back from the wait, where it still has them. Lock held.
     */
    private void takeBackLetGo(int slot) {
        if (letGo.isEmpty()) {
            return;
        }
        for (Iterator<LetGo> gone = letGo.iterator(); gone.hasNext();) {
            LetGo hold = gone.next();
            if (hold.slot() == slot) {
                gone.remove();
                if (LockFacts.heldByCallingThread(hold.held())) {
                    displaceWaiter(slot, hold.held());
                    owners.put(hold.held(), new int[] {slot, hold.holds()});
                }
            }
        }
    }

    /** Records one hold of {@code held} by {@code slot} fewer, if it has one. Lock held. */
    private void dropHold(int slot, Object held) {
        int[] owner = owners.get(held);
        if (owner != null && owner[0] == slot) {
            owner[1]--;
            if (owner[1] <= 0) {
                owners.remove(held);
                handOver(held);
            }
        }
    }

    /**
     * Ends the monitor wait of {@code slot}, if it has one, as an escape: the worker got its monitor
     * in code nobody wove and reached this call (a point, an outside wait, its end) without the
     * entry call that ends the wait in turn, so it ran unseen. Leaves its status to the caller.
     * Lock held.
     *
     * @return whether it had one
     */
    private boolean endUnseenMonitorWait(int slot) {
        if (monitorWait[slot] == null) {
            return false;
        }
        monitorWait[slot] = null;
        blockedFrames[slot] = null;
        escapes++;
        return true;
    }

    /**
     * A monitor waiter's acquire or release of some other lock: it got its monitor in code nobody
     * wove and is running on unseen, so it escapes here, before the table changes (#2112). The
     * caller grants, once it has changed the table, when this returns true. Lock held.
     *
     * @return whether the worker escaped here
     */
    private boolean escapeUnseenWaiter(int slot) {
        if (!endUnseenMonitorWait(slot)) {
            return false;
        }
        pending[slot] = null;
        status[slot] = Status.ESCAPED;
        if (running == slot) {
            running = -1;
        }
        return true;
    }

    /** Escapes every worker still recorded blocked on {@code held}. Lock held. */
    @SuppressWarnings("ReferenceEquality") // a monitor is one object, not an equal one
    private void escapeWaitersOn(Object held) {
        for (int i = 0; i < count; i++) {
            if (monitorWait[i] == held && pending[i] == held) { // NOPMD CompareObjectsWithEquals
                monitorWait[i] = null;
                blockedFrames[i] = null;
                pending[i] = null;
                status[i] = Status.ESCAPED;
                escapes++;
                atMonitors++;
            }
        }
    }

    /**
     * {@code slot} took {@code held}, which the table had handed to a waiter that has not woken
     * with it yet: the JVM let {@code slot} in first, as it may, so which of the two runs first was
     * its choice and not the seed's. The waiter escapes, and takes the monitor, when it gets it, as
     * an escaped worker would (#2112). Lock held.
     */
    @SuppressWarnings("ReferenceEquality") // a monitor is one object, not an equal one
    private void displaceWaiter(int slot, Object held) {
        int[] owner = owners.get(held);
        if (owner == null || owner[0] == slot) {
            return;
        }
        int waiter = owner[0];
        if (monitorWait[waiter] != held || pending[waiter] != null) { // NOPMD - identity
            return;
        }
        monitorWait[waiter] = null;
        blockedFrames[waiter] = null;
        status[waiter] = Status.ESCAPED;
        escapes++;
        atMonitors++;
        if (running == waiter) {
            running = -1;
            grantIfIdle();
        }
    }

    /**
     * Hands {@code held}, just let go, to the worker found blocked entering it (#2112): the JVM
     * gives it to that worker, so the table does too, at the release and not whenever the worker
     * wakes. With two or more blocked on it the JVM picks which, so each counts as an escape and
     * runs on uncontrolled until its next point. Lock held.
     */
    @SuppressWarnings("ReferenceEquality") // a monitor is one object, not an equal one
    private void handOver(Object held) {
        int waiter = -1;
        int waiters = 0;
        for (int i = 0; i < count; i++) {
            if (monitorWait[i] == held && pending[i] == held) { // NOPMD CompareObjectsWithEquals
                waiter = i;
                waiters++;
            }
        }
        if (waiters == 1) {
            owners.put(held, new int[] {waiter, 1});
            pending[waiter] = null;
        } else if (waiters > 1) {
            for (int i = 0; i < count; i++) {
                if (monitorWait[i] == held && pending[i] == held) { // NOPMD CompareObjectsWithEquals
                    monitorWait[i] = null;
                    blockedFrames[i] = null;
                    pending[i] = null;
                    status[i] = Status.ESCAPED;
                    escapes++;
                    atMonitors++;
                }
            }
        }
    }

    /**
     * Whether {@code slot} is a monitor waiter whose monitor is not yet handed over: blocked in the
     * JVM, so a turn given to it would go unused. Lock held.
     */
    @SuppressWarnings("ReferenceEquality") // a monitor is one object, not an equal one
    private boolean blockedOnMonitor(int slot) {
        return monitorWait[slot] != null && pending[slot] == monitorWait[slot]; // NOPMD - identity
    }

    /** Records one more hold of {@code held} by {@code slot}. Lock held. */
    private void take(int slot, Object held) {
        int[] owner = owners.get(held);
        if (owner == null) {
            owners.put(held, new int[] {slot, 1});
        } else if (owner[0] == slot) {
            owner[1]++;
        } else {
            // The table says another worker holds it, yet this one has it: that worker's release
            // was never seen (an exception out of a synchronized method is not woven). The JVM is
            // the authority on who holds a lock, so the record follows it.
            owner[0] = slot;
            owner[1] = 1;
        }
    }

    /**
     * Whether worker {@code slot} waits for a child or task the schedule can still see finish. One
     * that escaped will not: it runs, or waits never to run, outside the schedule, so its joiner
     * goes on to the real join or get and waits there, where watch() sees it. Held for an escaped
     * task, the joiner could never be granted, fallback or not, and the round hung until it timed
     * out (#1495). Lock held.
     */
    private boolean awaitsUnfinished(int slot) {
        int child = joining[slot];
        return child >= 0 && status[child] != Status.DONE && status[child] != Status.ESCAPED;
    }

    /** Whether worker {@code slot}'s pending step can proceed now. Lock held. */
    private boolean canProceed(int slot) {
        if (awaitsUnfinished(slot)) {
            return false;
        }
        Object wanted = pending[slot];
        if (wanted == null) {
            return true;
        }
        int[] owner = owners.get(wanted);
        return owner == null || owner[0] == slot;
    }

    /**
     * Hands the round to the highest-priority ready worker that can proceed, or, when every ready
     * worker waits on a lock another holds, to the highest-priority ready worker regardless, so a
     * deadlock in the code under test happens rather than stalling the scheduler. Lock held.
     */
    private void grant() {
        int best = -1;
        int anyReady = -1;
        for (int i = 0; i < count; i++) {
            if (status[i] != Status.READY || blockedOnMonitor(i)) {
                continue;
            }
            // A worker joining a child that is not done waits for it, fallback or not: the child is
            // either running or will join at its first point, and watch() sees one that ends first.
            if (!awaitsUnfinished(i) && (anyReady < 0 || priority[i] > priority[anyReady])) {
                anyReady = i;
            }
            if (canProceed(i) && (best < 0 || priority[i] > priority[best])) {
                best = i;
            }
        }
        if (best < 0) {
            best = anyReady;
            if (best >= 0) {
                fallbacks++;
            }
        }
        if (best == last) {
            turns.goesOn();
        } else if (last >= 0) {
            turns.stops(threadOf(last), whyStopped(last), steps);
        }
        running = best;
        acknowledged = false;
        grantedHold = null;
        if (best >= 0) {
            Object wanted = pending[best];
            if (wanted != null) {
                if (canProceed(best)) {
                    take(best, wanted);
                    grantedHold = wanted;
                }
                pending[best] = null;
            }
            joining[best] = -1;
            status[best] = Status.RUNNING;
            if (best != last) {
                turns.next(steps);
                last = best;
                streak = 0;
            }
        }
        lastProgress = System.nanoTime();
        turn.signalAll();
    }

    /**
     * Watches a monitor waiter granted the round after the hand-over that has not come back with
     * its monitor yet (#2112). Gone back to waiting in code nobody wove that took the monitor first,
     * ended there, or still not back after the stall bound because another thread took it, it ran
     * or waits unseen: an escape, and its hand-over hold, which it may never have had, is dropped.
     * Lock held.
     */
    private void watchGrantedWaiter(Worker current, long now) {
        Thread.State state = current.thread.getState();
        if (lock.hasQueuedThread(current.thread)) {
            return;                             // arriving at its entry call, as on the main path (#1065)
        }
        boolean ended = state == Thread.State.TERMINATED;
        if (!ended && state != Thread.State.WAITING && state != Thread.State.TIMED_WAITING
                && now - lastProgress <= STALL_NANOS) {
            return;
        }
        int slot = running;
        Object held = monitorWait[slot];
        monitorWait[slot] = null;
        blockedFrames[slot] = null;
        if (held != null) {
            int[] owner = owners.get(held);
            if (owner != null && owner[0] == slot) {
                owners.remove(held);
                handOver(held);
            }
        }
        status[slot] = ended ? Status.DONE : Status.ESCAPED;
        escapes++;
        running = -1;
        grant();
    }

    /**
     * Whether the running worker, blocked, waits to enter a monitor a peer paused at a point holds
     * (#2112), and if so records the wait and hands the round on. Not an escape: the peer holds it
     * until a release the schedule orders, so the wait follows from the holds alone, whenever this
     * watcher happens to see it. A {@code synchronized} method takes its monitor before its first
     * woven call, so no point can keep the worker from blocking there. Lock held.
     */
    private boolean waitsForPausedHolder(Worker current) {
        if (current.thread.isVirtual()) {
            return false;                       // ThreadMXBean does not report virtual threads
        }
        ThreadInfo info = Monitors.THREADS.getThreadInfo(current.thread.threadId());
        LockInfo wanted = info == null || info.getThreadState() != Thread.State.BLOCKED
                ? null : info.getLockInfo();
        if (wanted == null) {
            return false;
        }
        int slot = running;
        Object monitor = null;
        for (Map.Entry<Object, int[]> hold : owners.entrySet()) {
            Object held = hold.getKey();
            int holder = hold.getValue()[0];
            if (!(held instanceof Lock) && LockFacts.isMonitor(held, wanted)
                    && holder != slot && status[holder] == Status.READY && !blockedOnMonitor(holder)) {
                monitor = held;
                break;
            }
        }
        if (monitor == null) {
            return false;
        }
        StackTraceElement[] frames = SiteCapture.stackOf(current.thread);
        if (frames.length == 0) {
            return false;
        }
        monitorWait[slot] = monitor;
        blockedFrames[slot] = frames;
        pending[slot] = monitor;
        status[slot] = Status.READY;
        running = -1;
        grant();
        return true;
    }

    /** Loaded on the first monitor wait, so a round that has none never touches java.management. */
    private static final class Monitors {
        static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();
    }

    /** Waits, lock held, until the round is this worker's; watches the running worker meanwhile. */
    private void awaitTurn(Worker worker) {
        while (running != worker.slot && !closed) {
            try {
                // Signalled means the round changed hands just now, to a worker that has not
                // started yet; only a poll that timed out has a running worker to watch. An escaped one
                // can let a lock go while a peer takes turn after turn, so no poll ever times out.
                boolean timedOut = turn.awaitNanos(POLL_NANOS) <= 0L;
                checkEscapedHolders();
                if (timedOut) {
                    watch();
                }
            } catch (InterruptedException e) {
                // The round is being cancelled: run on uncontrolled rather than wait for a turn
                // that may never come, and keep the interrupt for the body to see.
                Thread.currentThread().interrupt();
                worker.free = true;
                int slot = worker.slot;
                status[slot] = Status.ESCAPED;
                pending[slot] = null;
                joining[slot] = -1;
                escapes++;
                if (running == slot) {
                    // grant() handed this worker the round in the instant the interrupt ended its
                    // wait, so it will never take the turn: give back the hold the grant took for its
                    // pending acquire, which a free worker's acquireAbandoned would not, and hand the
                    // round on. Left with it, the round stayed here, since watch() does not move a
                    // turn that was never acknowledged (#1495).
                    if (grantedHold != null) {
                        dropHold(slot, grantedHold);
                    }
                    running = -1;
                    // Not while a peer merely waits outside, at a rendezvous whose other parties need
                    // this turn to reach it (#1530); only while the workers are coming back.
                    if (!returning) {
                        grant();
                    }
                }
                return;
            }
        }
        if (running == worker.slot) {
            acknowledged = true;
            acknowledgedAt = System.nanoTime();
        }
    }

    /** Run by a waiting worker, lock held: at most once a poll interval, and only while a lock is held. */
    private void checkEscapedHolders() {
        if (escapes == 0 || owners.isEmpty()) {
            return;
        }
        long now = System.nanoTime();
        if (now - lastHoldCheck < POLL_NANOS) {
            return;
        }
        lastHoldCheck = now;
        if (dropHoldsWaitingWorkersLetGo()) {
            grantIfIdle();
        }
    }

    private static boolean isWaiting(Thread.State state) {
        return state == Thread.State.BLOCKED || state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING;
    }

    /**
     * Whether {@code thread}, just seen waiting, needs nothing from the round to go on (#2370): it waits for a lock of
     * the library's own records, or went on since, maybe to this schedule's own lock. After a garbage collection the JVM holds the lock of the queue
     * {@code HappensBefore} polls at every hook, so a body that never stopped was seen blocked there. The records are
     * in the detectors' package, where no hook makes a call of the user's; the user's code the records call is on top
     * of them in the stack, and so is not taken for theirs.
     */
    boolean goesOnByItself(Thread thread) {
        StackTraceElement[] frames = SiteCapture.stackOf(thread);
        if (!isWaiting(thread.getState()) || lock.hasQueuedThread(thread)) { // in this order, as in watch()
            return true;
        }
        for (StackTraceElement frame : frames) {
            String name = frame.getClassName();
            if (!name.startsWith("java.") && !name.startsWith("jdk.") && !name.startsWith("sun.")) {
                return name.startsWith("se.deversity.asynctest.diagnostics.");
            }
        }
        return false;
    }

    /**
     * Run by a waiting worker, lock held: moves the round on when the running worker has stopped
     * running without reaching a point, or when a worker never joined.
     */
    private void watch() {
        long now = System.nanoTime();
        if (running >= 0) {
            Worker current = slots[running];
            if (current == null && running >= workers) {
                watchArriving(now);
                return;
            }
            if (current == null || current.inside) {
                return;
            }
            if (!acknowledged) {
                if (monitorWait[running] != null) {
                    watchGrantedWaiter(current, now);
                }
                return;
            }
            Thread.State state = current.thread.getState();
            if (lock.hasQueuedThread(current.thread)) {
                // It entered this class's code after inside was read above and waits for the lock
                // this watcher holds: the scheduler's wait, not a blocked body (#1065). Asked after
                // the state, so a worker the state saw parked here is already in the queue.
                return;
            }
            if (state == Thread.State.TERMINATED) {
                // A child has no leave(): its thread ending is its leave. Not an escape: nothing ran
                // between its last point and its end but its own code, while every peer waited.
                status[running] = Status.DONE;
                running = -1;
                grant();
                return;
            }
            if (state == Thread.State.BLOCKED && waitsForPausedHolder(current)) {
                return;
            }
            boolean stalled = now - acknowledgedAt > STALL_NANOS;
            if (!stalled && isWaiting(state) && goesOnByItself(current.thread)) {
                return;
            }
            if (stalled || isWaiting(state)) {
                status[running] = Status.ESCAPED;
                escapes++;
                running = -1;
                dropHoldsWaitingWorkersLetGo();
                grant();
            }
        } else if (started && childEnded()) {
            grantIfIdle();
        } else if (!started && now - lastProgress > STALL_NANOS) {
            // A worker that never joined, most likely one that failed before the body: start
            // without it rather than wait out the round.
            started = true;
            escapes++;
            grant();
        }
    }
}
