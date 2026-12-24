package se.deversity.asynctest.diagnostics;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;

/**
 * The happens-before model the field-level detectors share: which recorded accesses are ordered
 * by synchronization, so that the two of them cannot race.
 *
 * <p><strong>Why this exists.</strong> {@code RaceConditionDetector}, {@code AtomicityValidator}
 * and {@code VisibilityMonitor} judge a pair of accesses from two threads by the locks held at
 * each, partitioned by the harness's own round boundaries. A lockset cannot see an ordering that
 * no lock provides, so a correct program that hands an object through a {@code BlockingQueue},
 * publishes it with a volatile flag or through a {@code ConcurrentHashMap}, or writes it before
 * {@code Thread.start} read as racing. Each detector used to grow its own excuse for one of these
 * shapes. This class is the one model they consult instead. {@code SelfGuard}'s per-round
 * sharing verdict, which the detectors watching one non-thread-safe instance share, consults it
 * too: a thread whose access it orders after the previous thread's took the instance over.
 *
 * <h2>The model</h2>
 *
 * <p>A vector clock per thread and per synchronization object, in the FastTrack style. A
 * <em>release</em> of an object merges the releasing thread's clock into the object's clock; an
 * <em>acquire</em> merges the object's clock into the acquiring thread's. A thread's own entry
 * advances before the first access it stamps after a release, so accesses before a release are
 * visible to whoever acquires it and accesses after it are not. {@link #fork} is a release to a
 * thread that has not started yet and {@link #join} an acquire of a thread that has finished.
 *
 * <p>An access is stamped with {@link #current()}, an immutable snapshot that changes only at a
 * synchronization event, so stamping is a thread-local read and allocates nothing. Access {@code a}
 * on thread {@code t} happens before access {@code b} when {@code b}'s stamp knows at least
 * {@code a}'s own entry for {@code t}.
 *
 * <h2>An edge only ever removes a finding</h2>
 *
 * <p>The detectors consult this model to excuse a pair, never to report one. A missing edge, from
 * an unwoven call, a dropped event or an access recorded without a stamp, leaves the detector with
 * the answer it had before the model existed. An edge this class invents where the program has
 * none would hide a real race, which is why every source below is one the Java memory model
 * itself names, and why each approximation is in the direction of fewer edges, with the
 * exceptions listed under Limits.
 *
 * <h2>Where edges come from</h2>
 *
 * <ul>
 *   <li>The four methods here, for tests that record by hand: {@link #release}, {@link #acquire},
 *       {@link #fork} and {@link #join}.
 *   <li>With the agent attached, from the calls it already substitutes: {@code Thread.start}, a
 *       {@code Thread.Builder} start and {@code Thread.startVirtualThread}, {@code Thread.join},
 *       and an {@code isAlive} that returned {@code false} (#834) or a {@code getState} that returned
 *       {@code TERMINATED}; an element offered to, and taken from or found in, a concurrent queue, map or
 *       {@code AtomicReference}, where an offer the container refused or a failed
 *       {@code compareAndSet} is withdrawn with {@link #retract} and publishes nothing; a
 *       {@code BlockingQueue.drainTo} whose target is a {@code List}, which acquires each element
 *       it moved, the last ones of the list (#1295); an element added to a collection that
 *       publishes its elements and read back by index, by a peek or by an iterator, and the
 *       value a {@code compute}-family call stores and returns (#1294);
 *       {@code CountDownLatch.countDown} and a successful {@code await};
 *       {@code Semaphore.release} and a successful acquire; a {@code CyclicBarrier.await},
 *       which releases into the generation it arrives in and, on a normal return, acquires it
 *       (#1246), the generation read under the barrier's own lock in the same hold the arrival
 *       takes, so a party arriving for the next generation never publishes into this one; the
 *       end of each task a woven {@code submit} or {@code execute} wrapped, which releases into
 *       its executor, and an {@code ExecutorService.awaitTermination} or {@code isTerminated}
 *       that returned {@code true} or a {@code close} that returned, each of which acquires it once the executor reports
 *       itself terminated (#1266); and, with {@code fields=true}, a
 *       volatile write of a field of an object and a read of the same field of the same object
 *       that returned the value the write stored. The weaver reports the value on both sides, the
 *       write just before its store and the read just after its load, and the reading thread
 *       acquires at the read, so everything it does afterwards is ordered, on whatever object: a
 *       node read through a volatile {@code next} included (#742, #804). A volatile clock is kept
 *       per object and field, the field compared by its simple name. An {@code AtomicReference}
 *       store and a {@code get} or {@code getAcquire} are the same model, on the slot (#741).
 *   <li>Since #2141: what a commons-pool2 factory's {@code passivateObject} or
 *       {@code validateObject} does on the returning thread, inside the {@code returnObject} the
 *       woven call site just released an object to, is released again with that object, since the
 *       pool's idle deque orders it before the next borrow. {@code AgentPoolHooks} decides, from
 *       the stack: the callback must sit right above that very {@code returnObject} frame.
 *   <li>Since #741: a {@code CompletableFuture} completed through {@code complete},
 *       {@code completeExceptionally} or an {@code obtrude} call, and a {@code join} or
 *       {@code get} that observed it, where a {@code complete} the future refused is withdrawn;
 *       a task submitted to a JDK {@code ExecutorService} or to
 *       {@code CompletableFuture.supplyAsync} or {@code runAsync}, which runs wrapped: it
 *       {@link #receive receives} the submitter's {@link #handOff stamp} before it starts, and a
 *       {@code get} or {@code join} of its future on the submitting thread receives the stamp it
 *       left when it ended; and each side of an {@code Exchanger}, which releases the object it
 *       hands over and acquires the one it gets back, and withdraws its release when the
 *       exchange failed.
 *   <li>Since #1307: a {@code FutureTask} whose {@code run()} the code under test calls itself,
 *       with no executor to wrap it, releases to the task when the run ends, and a {@code get}
 *       that observed the completion acquires it, on any thread.
 *   <li>Since #1315, with {@code fields=true}: a store into an {@code AtomicBoolean},
 *       {@code AtomicInteger} or {@code AtomicLong} through {@code set}, {@code getAndSet},
 *       {@code compareAndSet} or an increment, decrement or add, and a {@code get} that
 *       returned the value stored: the volatile-field model, on the atomic. A
 *       {@code compareAndSet} releases once it has won, so a lost one publishes nothing, and
 *       a read of what it stored waits for that release, as on a reference slot (below). Won or
 *       lost, it has read the value it found, and acquires what that value's store published, as
 *       a {@code get} does; every other atomic's and slot's does too. The one exception is a
 *       swap from 0 or {@code false} to 1 or {@code true}, which the lockset takes for a
 *       spinlock's acquire and which orders nobody, as no other lock hand-off does. An arithmetic update
 *       releases the value it is about to store, so one that loses to a concurrent update
 *       and retries has, until its own store, published to a reader of the winner's value.
 *   <li>Since #1445: the step that brings such a counter to zero, when it was only ever lowered
 *       or is a reference count (#2266), acquires what the earlier steps released ({@link #counted}).
 *       So does whoever compares a count that only ever went up with N and finds it there
 *       ({@link #countReached}).
 *   <li>Since #1247, with {@code fields=true}: a plain reference stored into a field under an
 *       exclusive lock, and a load of the same field of the same object under the same lock that
 *       returned that very object ({@link #releaseGuarded}, {@link #acquireGuarded}). The load
 *       is observed in every method (#1754), since a helper may run under its caller's lock.
 *   <li>Since #1596, with {@code fields=true}: the same for a reference stored into an element of
 *       an array and loaded from any element of the same array, under the same lock, returning
 *       that very object: an object pool kept in an array hands its objects over this way. Every
 *       reference element access is observed (#1815).
 *   <li>Since #1752, with {@code collections=true}: the same for an object put into a plain list
 *       or map, one that orders nothing itself, and taken out of the same list or map under the
 *       same lock, by {@code get}, {@code remove}, or the iterator's {@code next}.
 * </ul>
 *
 * <p>Plain lock and monitor hand-offs are deliberately not edges. The detectors judge lock
 * discipline with a lockset, which asks whether the accesses <em>could</em> race under another
 * schedule; ordering them by the one schedule the run happened to take would trade that
 * prediction for a coincidence. The one exception is an object handed over through a guarded
 * field (#1247) or array element (#1596): a reader that loaded it under the lock it was stored
 * under has it only because the store put it there, so the order is carried by the value in every schedule, as a queue
 * element's is.
 *
 * <h2>Limits</h2>
 *
 * <ul>
 *   <li>A volatile read finds the write it saw by the value it returned, among the field's last
 *       four releases from the latest back; a release precedes its store, so an earlier one is
 *       what a read returns while later writers have released and not yet stored (#813). A value
 *       two of them stored, a flag set to {@code true} twice, takes the later release, which
 *       orders a read made in that window after the later writer too; a value none of the four
 *       stored, because four later writers were in that window at once, acquires nothing. A
 *       reference is matched by identity, through a weak reference the release record holds, so
 *       an object sharing another's identity hash is not taken for it (#813). A volatile write
 *       inside a constructor releases once the super constructor has run (#813); one before
 *       it publishes nothing. A field named by its simple name through the manual methods
 *       meets every field of that name on the object, a field and the one it shadows alike;
 *       the agent names each by its declaring class (#813).
 *   <li>A reference slot's {@code compareAndSet} is released after the swap, because a failed one
 *       publishes nothing and a slot's release is never withdrawn. Three things keep a read of
 *       the swapped value ordered all the same (#1328). The swap is announced beforehand
 *       ({@link #swapping}), and a read waits for an announced swap of the very value it
 *       returned to end, for at most a millisecond, before it looks: a slot handed back and
 *       forth stores the same few states again and again, so an older release of the value is
 *       there more often than not. The hook notes
 *       what the slot had released before its read ({@link #releasedSoFar}) and the value is
 *       looked for there too. And a slot that has been swapped keeps sixteen releases, not
 *       four. A swapping thread that loses its processor for more than that millisecond between
 *       its store and its release is still announced, and the read takes that thread's clock
 *       (#1334). Every thread swapping a slot at once is announced, up to 256 (#1330). A release
 *       that more than sixteen completed swaps pushed out of the window before the read looked
 *       is found among the slot's last 32 releases to leave the window (#1331). What is left: a
 *       257th thread swapping one slot at once, and a release more than 48 completed swaps
 *       behind the read's lookup, each of which leaves the read with nothing and can only add a
 *       finding. One limit hides a finding instead: an object swapped out and back in after the
 *       read, by another thread that wrote to it in between, matches the read through its later
 *       store, which the read never saw, while that store is within reach (#813 has the same
 *       limit in the window).
 *   <li>A withdrawn release was visible for the length of the refused call, and one another
 *       thread folded into its own release in that time stays. An {@code addAll} into a queue
 *       that inherits {@code AbstractQueue}'s is offered element by element and withdraws the
 *       refused one. One into a queue that implements it itself, a {@code LinkedBlockingDeque} or
 *       a {@code ConcurrentLinkedQueue}, releases the batch first and, when it throws part way,
 *       withdraws every element the queue does not hold afterwards, judged by identity (#806).
 *   <li>A clock keeps at most 4,096 threads (#840). Past that the entries of threads that have
 *       ended go first, lowest ids first, and only then the lowest ids of running ones (#1172),
 *       which loses edges and never adds one; a thread never loses its own. A long run starts
 *       thousands of workers after the common pool's threads, so by id alone the pool threads,
 *       still working, went before every ended worker. Inside a run, a worker of an earlier
 *       round that has ended is retired at the next round's start, and stamps built from then on
 *       leave it out (#1857): the detectors pair only accesses of one round, and virtual workers
 *       are a new thread per body, so a shared clock otherwise grew by one entry per body. So
 *       is a thread a body started through a woven {@code Thread.start}, once it has ended
 *       (#1861); one still running keeps its entry.
 *   <li>A submitted task's end is found by the future its submitter was handed, among the last
 *       1,024 that thread submitted and has not got yet, or, by any thread, in a table of 4,096
 *       futures where a later one may have taken its place (#2278). An object handed through an {@code Exchanger} is released by
 *       identity like a queue element, so one object two pairs exchange at once orders each
 *       taker after both givers.
 *   <li>An element is released by its identity, whatever collection it goes into, so a thread that
 *       takes an object out of one collection, or finds it there, also comes after a thread that
 *       put the same object into another before.
 *   <li>A key found with {@code containsKey} or {@code contains}, and a refused {@code add} or
 *       {@code putIfAbsent}, meet the store of an equal key in a {@code ConcurrentHashMap} and its
 *       key sets by the key's hash code, so a store of another key with that hash code is met too,
 *       and the map's first 4,096 hash codes are all it keeps. Elsewhere, a
 *       {@code ConcurrentSkipListMap} or a {@code Collections.newSetFromMap} set say, only the very object
 *       is met, and a {@code String}, a boxed number or an enum constant is not met at all, since
 *       code with nothing to do with it shares it. Threads that add an equal key at once each
 *       release it first, so one that was refused may come after another that was.
 *   <li>A function a dependent {@code CompletableFuture} stage runs ({@code thenApply} and the
 *       rest) is ordered after the registering thread and the completions it waits for, and a
 *       join of its stage after it; an {@code Either} stage carries
 *       only the registering thread's clock (#741).
 *   <li>A {@code CyclicBarrier}'s barrier action is ordered after every party's arrival and
 *       before every party's return (#1267). A barrier whose fields cannot be read, because
 *       {@code java.util.concurrent} is not open to this library (collection weaving off, or the
 *       opening refused), orders nothing (#1246).
 *   <li>A pool's termination orders only the tasks that ran wrapped: on the JDK's executors,
 *       and on a {@code ThreadPoolExecutor} only inside a run. The common pool never terminates,
 *       so its {@code close}, which waits for nothing, and its {@code awaitTermination} order
 *       nothing, and neither does a {@code close} reached through {@code AutoCloseable} rather
 *       than {@code ExecutorService} (#1266).
 *   <li>A guarded hand-off (#1247) is found among the last four guarded stores of that field
 *       under that lock, as a volatile read is among four releases, and once a store leaves that
 *       window, under the object it stored, for up to four owners per object and 4,096 objects
 *       per field (#1753). Past those bounds, or when two puts of one object race, the load is
 *       left with nothing. The owner is compared by identity hash. A load the weaver does not
 *       see as guarded, in a helper called from inside a {@code synchronized} block of another
 *       method, or under a lock taken in a class that has no lock field, takes nothing either.
 *   <li>A {@code Phaser} phase is keyed by the root phaser and the phase number, for the last
 *       four phases of each root: a party that arrived and waits on a phase more than three
 *       behind the root's finds nothing to acquire and keeps its finding. A phase read before
 *       an arrival is exact, since the phase cannot advance without that party; a release the
 *       returned phase contradicts anyway is withdrawn (#1265).
 *   <li>Not yet observed: {@code execute} on a
 *       {@code ThreadPoolExecutor}, which hands its
 *       tasks back (on a {@code ForkJoinPool}, a {@code ScheduledThreadPoolExecutor} and the
 *       virtual-thread-per-task executor it is an edge to the task's start since #741), a task
 *       submitted to an executor outside the
 *       JDK, a dependent stage of a {@code CompletionStage} that is not a
 *       {@code CompletableFuture}, a plain or
 *       opaque {@code VarHandle} read, a reference slot whose field cannot be named (an adapted
 *       handle, or an updater while {@code java.util.concurrent.atomic} is closed to this
 *       library), and a validated {@code StampedLock} optimistic read. Code relying on those
 *       needs the manual methods. An updater's, an {@code AtomicReferenceArray}'s and a
 *       {@code VarHandle}'s volatile and acquiring reference reads are edges since #741.
 * </ul>
 *
 * <p>The state is process-wide, because ordering is a property of the execution rather than of one
 * test, and it is kept weakly: a synchronization object, a thread and a pending fork each drop out
 * once nothing else references them.
 *
 * @since 1.12.3
 */
@API(status = Status.EXPERIMENTAL)
public final class HappensBefore {

    /**
     * The most threads one clock remembers; see the class javadoc. 4,096 since #840: a tick costs
     * one small object whatever the clock's size, so only a join that learns something pays for
     * the size, and a non-owner that met a few hundred threads keeps the hand-off it follows.
     */
    static final int MAX_ENTRIES = 4096;

    /** Passed as the entry to keep when merging into a clock that belongs to no thread. */
    private static final long NO_OWNER = Long.MIN_VALUE;

    /** How many volatile field clocks a thread keeps at hand; a miss costs a lookup, not an edge. */
    static final int FIELD_CLOCK_CACHE = 8;

    /** Each thread's clock, created at its first synchronization event or stamp. */
    private static final ThreadLocal<ThreadClock> CLOCKS = ThreadLocal.withInitial(HappensBefore::start);

    /** Every thread's clock, so {@link #join} can read a finished thread's final one. */
    private static final Map<Thread, ThreadClock> THREADS =
            Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * The threads that have a clock, by id, so that a clock past the cap drops an ended thread's
     * entry before a running one's ({@link Stamp#join}, #1172).
     */
    private static final Map<Long, ThreadRef> RUNNING = new ConcurrentHashMap<>();

    /** Where {@link #RUNNING}'s references arrive once their thread is collected. */
    private static final ReferenceQueue<Thread> ENDED = new ReferenceQueue<>();

    /**
     * Workers of rounds that have finished, and threads the bodies started that had ended before a
     * later round opened (#1861), by id, whose entries no stamp built since needs (#1857). A lookup
     * allocates nothing: a set of boxed ids cost a {@code Long} per lookup, which pushed recording
     * past its allocation budget on JDK 21 and 25. A retirement allocates only when the set
     * doubles: a sorted copy of every id per round cost 8 bytes per id the run had retired, 16
     * when the new ids arrive out of order, as the runner's do, which passed invariant 15's budget
     * near round 2,500 of a virtual-thread run with a helper per body (#2136).
     * A detector pairs only accesses of the same round, and stamps never change once built, so a
     * finished round's own comparisons keep every entry. Virtual workers are a new thread per body,
     * and without this a clock passed through one shared field gained an entry per body ever run.
     */
    private static volatile RetiredIds retired = RetiredIds.holding(0);

    /**
     * How many ids {@link #retired} holds, published after each change, so the check that
     * {@code covers} and {@code join} make on every call is one load. A stale value is harmless: 0
     * skips a lookup, which keeps an entry, and a count above the set's only costs a probe.
     */
    private static volatile int retiredCount;

    /** Guards changes to {@link #retired}; readers take the set as it is, without it. */
    private static final Object RETIRING = new Object();

    /**
     * An insert-only open-addressing set of thread ids (#2136), at most half full, where 0 marks an
     * empty slot and is no thread's id. Inserts happen in place under {@link #RETIRING}; a lookup
     * reads without it. A slot only ever goes from empty to an id, so a lookup racing an insert
     * either finds the id or stops at an empty slot, as it would have just before the insert:
     * missing a retirement only keeps an entry. It never finds an id nobody retired, which would
     * drop an entry a stamp needs. Growing and forgetting build a new set and publish it whole.
     */
    private static final class RetiredIds {

        private static final long[] NOTHING = {};

        private final java.util.concurrent.atomic.AtomicLongArray slots;
        private final int mask;
        /** Ids held; read and written only under {@link #RETIRING}. */
        private int count;

        private RetiredIds(int capacity) {
            slots = new java.util.concurrent.atomic.AtomicLongArray(capacity);
            mask = capacity - 1;
        }

        /** {@return an empty set with room for {@code ids} ids} */
        static RetiredIds holding(int ids) {
            int capacity = 16;
            while (capacity < 2L * ids) {
                capacity <<= 1;
            }
            return new RetiredIds(capacity);
        }

        int size() {
            return count;
        }

        /** {@return whether {@code more} ids can be added without passing half full} */
        boolean fits(int more) {
            return 2L * (count + more) <= slots.length();
        }

        boolean contains(long id) {
            if (id == 0) {
                return false; // the empty slot's mark, which add never stores
            }
            int at = slotOf(id);
            while (true) {
                long held = slots.getOpaque(at);
                if (held == id) {
                    return true;
                }
                if (held == 0) {
                    return false;
                }
                at = (at + 1) & mask;
            }
        }

        /** Adds {@code id}, ignoring 0; the caller holds {@link #RETIRING} and has made room. */
        @edu.umd.cs.findbugs.annotations.SuppressFBWarnings(value = "AT_NONATOMIC_OPERATIONS_ON_SHARED_VARIABLE",
                justification = "count is read and written only under RETIRING")
        void add(long id) {
            if (id == 0) {
                return;
            }
            int at = slotOf(id);
            while (true) {
                long held = slots.get(at);
                if (held == id) {
                    return;
                }
                if (held == 0) {
                    slots.set(at, id);
                    count++;
                    return;
                }
                at = (at + 1) & mask;
            }
        }

        /** {@return a new set of these ids but those in {@code gone}, ascending, with room for {@code more}} */
        RetiredIds rebuilt(long[] gone, int more) {
            int kept = 0;
            for (int i = 0; i < slots.length(); i++) {
                long id = slots.get(i);
                if (id != 0 && Arrays.binarySearch(gone, id) < 0) {
                    kept++;
                }
            }
            // Sized for what stays, so the last run's unretire does not leave its largest set behind.
            RetiredIds next = holding(kept + more);
            for (int i = 0; i < slots.length(); i++) {
                long id = slots.get(i);
                if (id != 0 && Arrays.binarySearch(gone, id) < 0) {
                    next.add(id);
                }
            }
            return next;
        }

        private int slotOf(long id) {
            return Long.hashCode(id * 0x9E3779B97F4A7C15L) & mask;
        }
    }

    /** Clocks forked to threads that have not taken them up yet. */
    private static final Map<Thread, Stamp> FORKS =
            Collections.synchronizedMap(new WeakHashMap<>());

    /** Clocks of synchronization objects, by identity and weakly held. */
    private static final Map<IdentityKey.Weak, SyncClock> SYNC = new ConcurrentHashMap<>();

    /** Where {@link #SYNC} keys arrive once their object is collected. */
    private static final ReferenceQueue<Object> COLLECTED = new ReferenceQueue<>();

    /** The harness round token; see {@link #round()}. */
    private static final java.util.concurrent.atomic.AtomicLong ROUNDS =
            new java.util.concurrent.atomic.AtomicLong();

    private HappensBefore() {
    }

    /**
     * Declares that everything the calling thread did so far is published through {@code sync}.
     *
     * <p>Call it where the program makes a release: after writing a volatile field, before
     * offering to a concurrent queue, before {@code countDown}, before handing an object over by
     * any means the Java memory model orders. Whoever later calls {@link #acquire} on the same
     * object is ordered after every access this thread recorded before this call.
     *
     * @param sync the object the hand-off goes through, compared by identity; {@code null} is
     *             ignored
     */
    public static void release(@Nullable Object sync) {
        if (sync == null) {
            return;
        }
        releaseInto(CLOCKS.get(), syncClock(sync));
    }

    /** Merges {@code me} into {@code clock}, remembering the release for {@link #retract}. */
    private static void releaseInto(ThreadClock me, Clock clock) {
        Stamp mine = me.current;
        for (;;) {
            Stamp seen = clock.get();
            Stamp merged = seen == null ? mine : seen.join(mine, NO_OWNER);
            if (merged == seen) { // NOPMD CompareObjectsWithEquals - join returns its receiver when nothing changed
                me.forgetRelease();
                break;
            }
            if (clock.compareAndSet(seen, merged)) {
                me.lastRelease = clock;
                me.beforeLastRelease = seen;
                me.lastReleased = merged;
                break;
            }
        }
        // The next access this thread stamps must not look published by this release.
        me.published = true;
    }

    /**
     * The release half of a volatile field: everything the calling thread did so far is published
     * to whoever later acquires the same field of the same object (#742).
     *
     * <p>Per field, where {@link #release} is per object: a read of one volatile field does not
     * receive what a write of another published. Two names are one field when they are equal or
     * one is a dot-separated suffix of the other, so {@code com.example.Holder.ready},
     * {@code Holder.ready} and {@code ready} name one field, while {@code com.example.Sub.ready}
     * and {@code com.example.Base.ready}, a field and the one it shadows, are two. The agent
     * qualifies a field with the class that declares it, whatever static type the call site used.
     *
     * @param owner the object the field belongs to, the declaring class for a static field;
     *              {@code null} is ignored
     * @param field the field's name, qualified or simple
     */
    @API(status = Status.INTERNAL)
    public static void releaseVolatile(@Nullable Object owner, String field) {
        releaseVolatile(owner, field, 0L, false, null, false);
    }

    /**
     * The release half of a volatile write that knows the value it stores, which the agent's hook
     * does: as {@link #releaseVolatile(Object, String)}, and remembered as the release of that
     * value, so a read can take what the write it saw published and nothing a later write did
     * (#742).
     *
     * <p>Call it before the write instruction, so the release precedes every read that can return
     * the value. Allocates a small record when the release changes what the field published, and
     * nothing when the thread's clock and the value are both the ones already released.
     *
     * @param owner the object the field belongs to, the declaring class for a static field;
     *              {@code null} is ignored
     * @param field the field's name, qualified or simple
     * @param value the value stored: a primitive's bits, or a reference's identity hash, which
     *              {@link #releaseVolatileReference} improves on
     */
    @API(status = Status.INTERNAL)
    public static void releaseVolatile(@Nullable Object owner, String field, long value) {
        releaseVolatile(owner, field, value, true, null, false);
    }

    /**
     * The release half of a volatile write of a reference, which the agent's hook does: as
     * {@link #releaseVolatile(Object, String, long)} with the object's identity hash, and the
     * object itself compared by identity, so a read of another object that shares the hash does
     * not take this release (#813).
     *
     * <p>The object is referred to weakly, by the record the release allocates anyway, so this
     * allocates nothing more than the hash form and keeps nothing alive the program stored.
     *
     * @param owner the object the field belongs to, the declaring class for a static field;
     *              {@code null} is ignored
     * @param field the field's name, qualified or simple
     * @param value the object stored, {@code null} included
     * @since 1.12.3
     */
    @API(status = Status.INTERNAL)
    public static void releaseVolatileReference(@Nullable Object owner, String field,
                                                @Nullable Object value) {
        releaseVolatile(owner, field, System.identityHashCode(value), true, value, true);
    }

    /**
     * {@link #releaseVolatileReference} for a slot that holds a stamp or a mark with its reference: a read takes
     * the release only when it returned both, so one that found the mark still unset does not come after the
     * thread about to set it.
     *
     * @param owner the object the slot belongs to; {@code null} is ignored
     * @param field the slot's name within it
     * @param value the object stored, {@code null} included
     * @param stamp the stamp stored with it, a mark as 0 or 1
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static void releasePair(@Nullable Object owner, String field, @Nullable Object value, int stamp) {
        releaseVolatile(owner, field, pair(value, stamp), true, value, true);
    }

    /** {@return what a release of the pair is known by, next to the object itself}: its stamp above the hash. */
    private static long pair(@Nullable Object value, int stamp) {
        return ((long) stamp << 32) | System.identityHashCode(value); // an identity hash is never negative
    }

    private static void releaseVolatile(@Nullable Object owner, String field, long value,
                                        boolean known, @Nullable Object stored,
                                        boolean reference) {
        releaseVolatile(owner, field, value, known, stored, reference, false);
    }

    /**
     * The same, and when {@code guarded} the field is a lock's guarded hand-off ({@link
     * #releaseGuarded}), whose releases are kept per object once they leave the field's window
     * (#1753).
     */
    private static void releaseVolatile(@Nullable Object owner, String field, long value,
                                        boolean known, @Nullable Object stored,
                                        boolean reference, boolean guarded) {
        if (owner == null) {
            return;
        }
        ThreadClock me = CLOCKS.get();
        FieldClock clock = fieldClock(me, owner, field);
        if (guarded && !clock.guarded) {
            clock.guarded = true;
        }
        Release installed = clock.release(me.current, value, known, stored, reference);
        me.lastVolatileClock = installed == null ? null : clock;
        me.lastVolatileRelease = installed;
        // An object's release can no longer be retracted once a volatile field has released.
        me.forgetRelease();
        me.published = true;
    }

    /**
     * The acquire half of a volatile field, for a caller that records a volatile read after it
     * was made: the calling thread receives what earlier {@link #releaseVolatile} calls on the same
     * field of the same object published, and nothing another field's write published.
     *
     * @param owner the object the field belongs to; {@code null} or one never released is ignored
     * @param field the field's name, qualified or simple
     */
    @API(status = Status.INTERNAL)
    public static void acquireVolatile(@Nullable Object owner, String field) {
        if (owner == null) {
            return;
        }
        SyncClock clock = SYNC.get(new IdentityKey.Weak(owner, null));
        FieldClock fieldClock = clock == null ? null : clock.find(field);
        if (fieldClock != null) {
            acquireStamp(CLOCKS.get(), fieldClock.published());
        }
    }

    /**
     * The acquire half of a volatile read that knows the value it returned, which the agent's
     * hook does, called after the read instruction: the calling thread receives what the write
     * that stored {@code value} published, which under the Java memory model is every release of
     * the field up to and including that write, and nothing a later write published (#742).
     *
     * <p>The write is found by its value among the field's last four releases, from the latest
     * back: a read returns an earlier release's value while later writers have released and not
     * yet stored (#813). A value none of them stored acquires nothing. Taken into the thread's
     * clock, so every later access of the thread is ordered, whatever object it is on: a node read
     * through a volatile {@code next} included (#804). Allocation-free unless the thread's clock
     * learns something, and for a field the thread has not used recently a lookup.
     *
     * @param owner the object the field belongs to, the declaring class for a static field;
     *              {@code null} is ignored
     * @param field the field's name, qualified or simple
     * @param value the value read: a primitive's bits, or a reference's identity hash, which
     *              {@link #acquireVolatileReference} improves on
     */
    @API(status = Status.INTERNAL)
    public static void acquireVolatile(@Nullable Object owner, String field, long value) {
        if (owner == null) {
            return;
        }
        ThreadClock me = CLOCKS.get();
        FieldClock clock = fieldClock(me, owner, field);
        // As acquireStored: a swap of the value may be about to release it, and one that stalled is taken as it is.
        acquireStamp(me, clock.awaitSwapOf(PRIMITIVE, value, me));
        acquireStamp(me, clock.publishedBy(value, null, false));
    }

    /**
     * A counter kept in {@code field} is about to move from {@code seen} to {@code next}: when that raises
     * it, it is a gauge and no countdown for {@link #counted}, unless it is a reference count (#2266):
     * one raised from 1 before any step left something of it, and never raised from zero. A permit count
     * is lowered first, or goes to zero and is raised from there. Called before the store, so a thread
     * that then takes the raise back finds the mark; an attempt that loses leaves it, which adds a finding
     * unless it was a swap that expected a 1 the counter never held.
     *
     * @param owner the object the field belongs to; {@code null} is ignored
     * @param field the field's name, as its releases name it; {@code null} is ignored
     * @param seen  the value the store expects
     * @param next  the value it stores
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static void raising(@Nullable Object owner, @Nullable String field, long seen, long next) {
        ThreadClock me = CLOCKS.get();
        if (owner == null || field == null || next == seen) {
            me.lastCount.forget();
            return;
        }
        FieldClock clock = fieldClock(me, owner, field);
        Release released = me.lastVolatileClock == clock ? me.lastVolatileRelease : null; // NOPMD CompareObjectsWithEquals - the same clock
        me.lastCount.moving(clock, released == null ? null : released.stamp, seen, next);
        clock.moving(seen, next);
    }

    /**
     * A counter kept in {@code field} moved from {@code seen} to {@code next}, called after that store
     * and its {@link #releaseVolatile(Object, String, long)}. The step that brings a countdown to zero
     * acquires what every earlier step released (#1445): whoever takes the last of N comes after the
     * other N - 1 in every schedule, which is why the last one out may read what they all wrote. A
     * counter that was raised ({@link #raising}) and is no reference count is a gauge, and reaches zero by the luck of one
     * schedule; ordering by that would hide a race the next schedule has, so it acquires nothing.
     *
     * <p>A gauge that starts full, a permit count of N, looks like a countdown until its first permit
     * comes back, and one raised through a plain {@code set} or a {@code VarHandle} swap looks like one
     * for good. A gauge that starts at 1 and is raised first, a pool's size, looks like a reference count
     * until it is raised from zero. Taking its last permit then orders the taker after the earlier takers'
     * writes from before their takes, in that schedule only.
     *
     * @param owner the object the field belongs to; {@code null} is ignored
     * @param field the field's name, as the release named it
     * @param seen  the value before the step
     * @param next  the value after it
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static void counted(@Nullable Object owner, String field, long seen, long next) {
        if (owner == null || next != 0L || seen <= 0L) {
            return;
        }
        ThreadClock me = CLOCKS.get();
        FieldClock clock = fieldClock(me, owner, field);
        if (!clock.isGauge()) {
            acquireStamp(me, clock.publishedBy(next, null, false));
        }
    }

    /**
     * This thread compared what its last raise of a counter returned with {@code value}, and they were
     * equal: {@code if (done.incrementAndGet() == parties)} (#2266). When nobody ever lowered the counter
     * ({@link #raising}), whoever finds that acquires what every earlier step released, since the one that
     * brings a count to N comes after the other N - 1 in every schedule. A counter that was lowered is a
     * gauge and passes N by the luck of one schedule. Where more parties count than N, who came before the
     * Nth is luck as well, and the finder is ordered after those that did; after one that came later too,
     * if that one lost a race for an earlier value (#1316).
     *
     * @param value the number the count was compared with; one this thread's last raise did not return is
     *              ignored
     * @param site  the raise the count came from ({@link #countMade}); any but the thread's last is ignored
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static void countReached(long value, int site) {
        ThreadClock me = CLOCKS.get();
        acquireStamp(me, me.lastCount.completed(value, site));
    }

    /**
     * The first half of {@link #countReached} where the comparison and the jump on it are two instructions
     * (#2266): whether the count met the number it was compared with. An unequal comparison is told as well, or
     * the jump after it would take the one before, a limit check's, for its own.
     *
     * @param one   one side of the comparison
     * @param other the other side
     * @param site  the raise the count came from
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static void countMeets(long one, long other, int site) {
        CLOCKS.get().lastCount.meets(one, other, site);
    }

    /**
     * The other half: the code jumps on that comparison as whoever completes a count does. Does what
     * {@link #countReached} does when the comparison just made found the count equal ({@link #countMeets}), and nothing otherwise.
     *
     * @param site the raise the count came from
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static void countFound(int site) {
        ThreadClock me = CLOCKS.get();
        acquireStamp(me, me.lastCount.found(site));
    }

    /**
     * This thread's last raise of a counter was the one the woven code calls {@code site}, so a later
     * {@link #countReached} can say which count it compared (#2266). Another counter that the thread
     * raises in between, in a callback or further down in a loop, takes that name away, unless the same
     * instruction raises it, in a method that calls itself.
     *
     * @param site   the number of the raise in the woven code, never 0
     * @param before whether the raise returned what the counter held before it
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static void countMade(int site, boolean before) {
        CLOCKS.get().lastCount.made(site, before);
    }

    /**
     * The acquire half of a volatile read of a reference, which the agent's hook does: as
     * {@link #acquireVolatile(Object, String, long)}, matching a release made by
     * {@link #releaseVolatileReference} only when it stored this very object, so an object that
     * merely shares its identity hash orders nothing (#813).
     *
     * @param owner the object the field belongs to, the declaring class for a static field;
     *              {@code null} is ignored
     * @param field the field's name, qualified or simple
     * @param value the object read, {@code null} included
     * @since 1.12.3
     */
    @API(status = Status.INTERNAL)
    public static void acquireVolatileReference(@Nullable Object owner, String field,
                                                @Nullable Object value) {
        acquireVolatileReference(owner, field, value, null);
    }

    /**
     * {@return what {@code owner}'s reference slot {@code field} has released so far, for a hook
     * to take before its read and hand {@link #acquireVolatileReference(Object, String, Object,
     * Object)} after it; {@code null} for nothing}
     *
     * <p>A slot keeps its last few releases, and a read looks for the one that stored its value
     * only after it returned. A reader that loses its processor in between finds the slot several
     * swaps on and its own release gone, and its use of the object read as a race (#1328). What
     * was released before the read cannot be lost that way.
     *
     * @param owner the object the slot belongs to; {@code null} is ignored
     * @param field the slot's name within it; {@code null} is ignored
     * @since 1.14.3
     */
    @API(status = Status.INTERNAL)
    public static @Nullable Object releasedSoFar(@Nullable Object owner, @Nullable String field) {
        if (owner == null || field == null) {
            return null;
        }
        return fieldClock(CLOCKS.get(), owner, field).latest();
    }

    /**
     * {@link #acquireVolatileReference(Object, String, Object)} for a hook that took
     * {@link #releasedSoFar} before its read: a value none of the slot's latest releases stored is
     * looked for among the ones that had landed before the read as well (#1328). Those stored
     * their values before the read ran, so one that stored this very object is a release the read
     * saw, the same rule as for the latest ones; nothing a later write published is taken.
     *
     * @param owner  the object the slot belongs to; {@code null} is ignored
     * @param field  the slot's name within it
     * @param value  the object read, {@code null} included
     * @param before what {@link #releasedSoFar} returned before the read; {@code null} for nothing
     * @since 1.14.3
     */
    @API(status = Status.INTERNAL)
    public static void acquireVolatileReference(@Nullable Object owner, String field,
                                                @Nullable Object value, @Nullable Object before) {
        if (owner != null) {
            acquireStored(owner, field, value, 0, before);
        }
    }

    /**
     * {@link #acquireVolatileReference(Object, String, Object, Object)} for a slot that holds a stamp or a mark
     * with its reference, as {@link #releasePair} releases it.
     *
     * @param owner  the object the slot belongs to; {@code null} is ignored
     * @param field  the slot's name within it
     * @param value  the object read, {@code null} included
     * @param stamp  the stamp read with it, a mark as 0 or 1
     * @param before what {@link #releasedSoFar} returned before the read; {@code null} for nothing
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static void acquirePair(@Nullable Object owner, String field, @Nullable Object value, int stamp,
                                   @Nullable Object before) {
        if (owner != null) {
            acquireStored(owner, field, value, stamp, before);
        }
    }

    /**
     * {@link #acquireVolatileReference(Object, String, Object)} for a swap that has just won and expected
     * {@code value}, called while it is still announced ({@link #swapping}): it never waits, since another thread may
     * be waiting for this one's release.
     *
     * @param owner the object the slot belongs to; {@code null} is ignored
     * @param field the slot's name within it; {@code null} is ignored
     * @param value the object the swap found, {@code null} included
     * @return {@code false} when another thread is between its store of the object and the release of it, so there is
     *         nothing to acquire yet; the caller calls {@link #acquireVolatileReference(Object, String, Object)} once
     *         it has released its own store and ended its announcement
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static boolean acquireReferenceIfReleased(@Nullable Object owner, @Nullable String field,
                                                     @Nullable Object value) {
        return acquireIfReleased(owner, field, value == null ? NO_REFERENCE : value, 0L, pair(value, 0), value, true);
    }

    /**
     * {@link #acquireReferenceIfReleased} for a slot that holds a stamp or a mark with its reference.
     *
     * @param owner the object the slot belongs to; {@code null} is ignored
     * @param field the slot's name within it; {@code null} is ignored
     * @param value the object the swap found, {@code null} included
     * @param stamp the stamp it found with it, a mark as 0 or 1
     * @return as {@link #acquireReferenceIfReleased}; the call to make later is {@link #acquirePair}
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static boolean acquirePairIfReleased(@Nullable Object owner, @Nullable String field,
                                                @Nullable Object value, int stamp) {
        return acquireIfReleased(owner, field, value == null ? NO_REFERENCE : value, stamp, pair(value, stamp), value,
                true);
    }

    /**
     * {@link #acquireReferenceIfReleased} for a primitive.
     *
     * @param owner the object the slot belongs to; {@code null} is ignored
     * @param field the slot's name within it; {@code null} is ignored
     * @param value the value the swap found, as its bits
     * @return as {@link #acquireReferenceIfReleased}; the call to make later is
     *         {@link #acquireVolatile(Object, String, long)}
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static boolean acquireVolatileIfReleased(@Nullable Object owner, @Nullable String field, long value) {
        return acquireIfReleased(owner, field, PRIMITIVE, value, value, null, false);
    }

    private static boolean acquireIfReleased(@Nullable Object owner, @Nullable String field, Object announced,
                                             long announcedBits, long bits, @Nullable Object value,
                                             boolean reference) {
        if (owner == null || field == null) {
            return true;
        }
        ThreadClock me = CLOCKS.get();
        FieldClock clock = fieldClock(me, owner, field);
        if (clock.isBeingSwappedIn(announced, announcedBits, me)) {
            return false;
        }
        acquireStamp(me, clock.publishedBy(bits, value, reference));
        return true;
    }

    /** What a swap announces in the place of a {@code null} reference. */
    private static final Object NO_REFERENCE = new Object();

    /**
     * Given in the place of {@link #releasedSoFar} when a swap is announced: its slot has just been seen to hold
     * something else than the swap expects. A reader of the value it would store waits for such a swap to end, since the
     * expected value may have come back before it was made, but where the wait runs out it takes nothing of its thread:
     * far more of them lose than win.
     */
    @API(status = Status.INTERNAL)
    public static final Object DOUBTFUL = new Object();

    /** What a swap of a primitive announces, with its bits. */
    private static final Object PRIMITIVE = new Object();

    /** Orders the calling thread after the store of {@code value} with {@code stamp}, 0 for a slot that has none. */
    private static void acquireStored(Object owner, String field, @Nullable Object value, int stamp,
                                      @Nullable Object before) {
        ThreadClock me = CLOCKS.get();
        FieldClock clock = fieldClock(me, owner, field);
        long bits = pair(value, stamp);
        // A swap of this object into this slot may be between its store and its release (#1328): let it finish
        // first. The slot may still keep the release of an earlier store of the same object, a constant that names a
        // state, and the read would take that one for the one it saw. A swap still announced when the wait runs out
        // stored the object this read returned, unless another store of it has been released since the announcement,
        // and then the read takes what its thread had done by then (#1334).
        Stamp stalled = clock.awaitSwapOf(value == null ? NO_REFERENCE : value, stamp, me);
        acquireStamp(me, stalled);
        Stamp published = clock.publishedBy(bits, value, true);
        if (published == null && before instanceof Release earlier) {
            published = earlier.publishedBy(bits, value, true, Release.KEPT_SWAPPED);
        }
        if (published == null && stalled == null && value != null) {
            // A reader that lost its processor while more swaps completed than the slot keeps
            // finds its value's release only where the slot keeps what left the window, by
            // the object it stored (#1331). A swap still announced is the later store.
            published = clock.leftPublishedBy(bits, value);
        }
        acquireStamp(me, published);
    }

    /**
     * The release half of a plain reference store made under an exclusive lock (#1247): what the
     * calling thread did so far is published to a load of the same field of the same object made
     * under the same lock that returns this very object.
     *
     * <p>A reader holding that object has it only because this store put it there, so in every
     * schedule in which the reader has the object at all, this critical section preceded the
     * load's. That is what makes this an edge where a monitor hand-off in general is not: the
     * order is carried by the value, not by the one schedule the run took. A store under no
     * lock, or under a read lock, publishes nothing. One release per exclusive lock held, keyed by
     * the lock and the field, with the owner and the object in the value, so a load of the same
     * object through another owner, another field or another lock takes nothing.
     *
     * <p>Call it after the store's access was recorded and before the store, from the hook that
     * sees the stored reference. Allocates a small record per lock held when the release changes
     * what was published, and nothing when no lock is held.
     *
     * @param owner  the object the field belongs to, the declaring class for a static field;
     *               {@code null} is ignored
     * @param field  the field's name, qualified as the agent names it
     * @param stored the object stored; {@code null} publishes nothing
     * @since 1.15.0
     */
    @API(status = Status.INTERNAL)
    public static void releaseGuarded(@Nullable Object owner, String field,
                                      @Nullable Object stored) {
        if (owner == null || stored == null) {
            return;
        }
        int depth = HeldLocks.depth();
        if (depth == 0) {
            return;
        }
        long value = guardedValue(owner, stored);
        for (int i = 0; i < depth; i++) {
            Object lock = HeldLocks.exclusiveFromTopAsLastConfirmed(i);
            if (lock != null) {
                releaseVolatile(lock, field, value, true, stored, true, true);
            }
        }
    }

    /**
     * The acquire half of {@link #releaseGuarded}: a plain reference load made under an exclusive
     * lock that returned {@code loaded} receives what a store of that object into the same field
     * of the same owner, made under the same lock, published (#1247).
     *
     * <p>Call it right after the load. A load under no lock, of {@code null}, or of an object no
     * guarded store published, takes nothing, and allocates nothing.
     *
     * @param owner  the object the field belongs to, the declaring class for a static field;
     *               {@code null} is ignored
     * @param field  the field's name, qualified as the agent names it
     * @param loaded the object the load returned
     * @since 1.15.0
     */
    @API(status = Status.INTERNAL)
    public static void acquireGuarded(@Nullable Object owner, String field,
                                      @Nullable Object loaded) {
        if (owner == null || loaded == null) {
            return;
        }
        int depth = HeldLocks.depth();
        if (depth == 0) {
            return;
        }
        long value = guardedValue(owner, loaded);
        ThreadClock me = CLOCKS.get();
        for (int i = 0; i < depth; i++) {
            Object lock = HeldLocks.exclusiveFromTopAsLastConfirmed(i);
            if (lock == null) {
                continue;
            }
            FieldClock clock = existingFieldClock(me, lock, field);
            if (clock != null) {
                Stamp published = clock.publishedBy(value, loaded, true);
                // A busy pool stores more objects under the lock than the window keeps (#1753).
                acquireStamp(me, published != null ? published : clock.agedPublishedBy(value, loaded));
            }
        }
    }

    /**
     * Tags the release of a use (#1814) so that only a take matches it, never a plain load: the
     * low half is non-zero, so a tagged value cannot equal the plain value of the same object.
     */
    private static final long USE_TAG = 0x2B99_2DDFL << 32 | 0x5EED_1814L;

    /**
     * Remembers that the calling thread loaded {@code loaded} from {@code owner}'s {@code field}
     * under each exclusive lock it holds (#1814). When it lets go of that lock, what it did while
     * holding it is published to a later take of the same object out of the same field under the
     * same lock ({@link #takeGuarded}). Netty's listener list is changed in place this way, under
     * the promise's monitor, and then taken out of its field to be read after the lock.
     *
     * <p>Call it right after the load. A load under no lock, or of {@code null}, keeps nothing.
     *
     * @param owner  the object the field belongs to, the declaring class for a static field;
     *               {@code null} is ignored
     * @param field  the field's name, qualified as the agent names it
     * @param loaded the object the load returned
     * @since 1.15.1
     */
    @API(status = Status.INTERNAL)
    public static void noteGuardedUse(@Nullable Object owner, String field, @Nullable Object loaded) {
        if (owner != null && loaded != null) {
            HeldLocks.noteUse(owner, field, loaded);
        }
    }

    /**
     * A store into {@code owner}'s {@code field} under a lock, made by a thread that loaded another
     * object from that field under the same lock: a take of that object (#1814). The thread
     * receives what every thread that used the object under the lock published when it let go.
     *
     * <p>This is an edge in every schedule, as {@link #releaseGuarded} is: a thread can use the
     * object only while it is in the field, and the take removes it, so every such use came
     * first. A thread that only reads the object and leaves it in the field takes nothing, since
     * a later use may still follow it.
     *
     * <p>Call it before the store, from the hook that sees the stored value.
     *
     * @param owner  the object the field belongs to, the declaring class for a static field;
     *               {@code null} is ignored
     * @param field  the field's name, qualified as the agent names it
     * @param stored the value stored, {@code null} included
     * @since 1.15.1
     */
    @API(status = Status.INTERNAL)
    public static void takeGuarded(@Nullable Object owner, String field, @Nullable Object stored) {
        if (owner != null) {
            HeldLocks.take(owner, field, stored);
        }
    }

    /** Publishes a use as {@code lock} is let go; see {@link #noteGuardedUse}. */
    static void releaseUse(Object lock, Object owner, String field, Object used) {
        releaseVolatile(lock, field, guardedValue(owner, used) ^ USE_TAG, true, used, true, true);
    }

    /** Receives every use of {@code used} published under {@code lock}; see {@link #takeGuarded}. */
    static void acquireUse(Object lock, Object owner, String field, Object used) {
        ThreadClock me = CLOCKS.get();
        FieldClock clock = existingFieldClock(me, lock, field);
        if (clock != null) {
            long value = guardedValue(owner, used) ^ USE_TAG;
            Stamp published = clock.publishedBy(value, used, true);
            acquireStamp(me, published != null ? published : clock.agedPublishedBy(value, used));
        }
    }

    /**
     * {@return whether the calling thread holds any lock the library knows of} A guarded hand-off
     * (#1247, #1752) needs one, so a caller can skip wrapping an iterator when it holds none.
     *
     * @since 1.15.1
     */
    @API(status = Status.INTERNAL)
    public static boolean holdsAnyLock() {
        return HeldLocks.depth() > 0;
    }

    /**
     * {@return the value a guarded release records: the owner's identity hash above the stored
     * object's}, so one lock and field shared by several owners keep their stores apart. The
     * object itself is still compared by identity; only the owner is compared by hash.
     */
    private static long guardedValue(Object owner, Object object) {
        return ((long) System.identityHashCode(owner) << 32)
                | (System.identityHashCode(object) & 0xFFFF_FFFFL);
    }

    /**
     * {@return the clock of {@code owner}'s {@code field} when something has been released to it,
     * {@code null} otherwise}: {@link #fieldClock} without creating one, for a load that has
     * nothing to learn from a field nobody released.
     */
    @SuppressWarnings("ReferenceEquality") // the cached name is the same constant, by identity
    @edu.umd.cs.findbugs.annotations.SuppressFBWarnings(value = "ES_COMPARING_PARAMETER_STRING_WITH_EQ",
            justification = "a cache hit test by identity: a different String with the same text is "
                    + "only a miss, which hashes it again")
    private static @Nullable FieldClock existingFieldClock(ThreadClock me, Object owner,
                                                           String field) {
        FieldClock[] cache = me.fieldClocks;
        if (cache != null) {
            for (FieldClock clock : cache) {
                if (clock != null && clock.is(owner, field)) {
                    return clock;
                }
            }
        }
        SyncClock sync = SYNC.get(new IdentityKey.Weak(owner, null));
        if (sync == null) {
            return null;
        }
        // An agent's field name is the constant its call site loads, so the same String comes
        // back load after load; hashing it again was a quarter of a fields=true run (#1973).
        if (me.hashedField != field) { // NOPMD CompareObjectsWithEquals - identity is the point
            me.hashedFieldHash = simpleNameHash(field);
            me.hashedField = field;
        }
        return sync.find(field, me.hashedFieldHash);
    }

    /**
     * Announces that the calling thread is about to try to swap {@code value} into a reference
     * slot, with a compare-and-set that may fail (#1328).
     *
     * <p>A successful swap is released after it, because a failed one publishes nothing and a
     * volatile field's release is never withdrawn (#742). That leaves an instant in which a read
     * already returns the value and its release has not landed. The announcement lets such a read
     * wait for {@link #swapEnded} before it looks, also when an older release stored the same
     * object: a state the slot has returned to was stored more than once. A failed swap leaves no
     * trace.
     *
     * <p>A swapping thread can lose its processor between its store and its release for longer
     * than a reader waits, which a loaded CI runner does about once in eight runs of 40 rounds
     * on four cores (#1334). A read that returned the object and finds its swap still announced
     * after the wait takes the announcing thread's clock too, unless another store of the object
     * was released since the announcement: with none, that swap is how the object reached the slot,
     * so everything its thread did before announcing is before the read. What this gets wrong is an
     * object that the slot held before the announcement, or that an unwoven store put there, while
     * another thread's failing swap of the same object is stalled: the read is then ordered after a
     * thread that published nothing. So read the slot first, and announce the swap as {@link #DOUBTFUL} when that
     * read returned something else than it expects. That still leaves a swap that stores the object it expects, and
     * one through a handle whose reads do not say what its swaps compare.
     *
     * <p>A thread that waits for others while it is announced itself can meet one that waits for it;
     * {@link #acquireReferenceIfReleased} is the lookup that does not wait.
     *
     * <p>Call it before the swap and {@link #swapEnded} after the release, on the same thread,
     * from a {@code finally}: a swap that throws stored nothing, and an announcement it left
     * behind would order a later read of the object after the thrower (#1356). A
     * thread announces one swap at a time: a new announcement ends the last. Allocates an eight
     * entry table the first time a slot is swapped, another the first time more than eight
     * threads swap it at once, and so on to 256 (#1330), and nothing after. A thread past the
     * 256th swapping a slot at once is not announced, and its reader keeps the answer it had
     * before.
     *
     * @param owner the object the slot belongs to; {@code null} is ignored
     * @param field the slot's name within it; {@code null} is ignored
     * @param value the object the swap would store, {@code null} included
     * @since 1.14.3
     */
    @API(status = Status.INTERNAL)
    public static void swapping(@Nullable Object owner, @Nullable String field,
                                @Nullable Object value) {
        swapping(owner, field, value, releasedSoFar(owner, field));
    }

    /**
     * {@link #swapping(Object, String, Object)} for a hook that read the slot first. A store of the object that was
     * released between that read and the announcement is what beat this swap, so a read that returns the object
     * comes after that store and not after this thread.
     *
     * @param owner  the object the slot belongs to; {@code null} is ignored
     * @param field  the slot's name within it; {@code null} is ignored
     * @param value  the object the swap would store, {@code null} included
     * @param before what {@link #releasedSoFar} returned before the hook read the slot, or {@link #DOUBTFUL};
     *               {@code null} for nothing
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static void swapping(@Nullable Object owner, @Nullable String field, @Nullable Object value,
                                @Nullable Object before) {
        if (owner != null && field != null) {
            announce(owner, field, value == null ? NO_REFERENCE : value, 0L, false, before);
        }
    }

    /**
     * {@link #swapping(Object, String, Object, Object)} for a primitive: an atomic number or flag, or a field that
     * an updater or a handle swaps.
     *
     * @param owner  the object the slot belongs to; {@code null} is ignored
     * @param field  the slot's name within it; {@code null} is ignored
     * @param value  the value the swap would store, as its bits
     * @param before what {@link #releasedSoFar} returned before the hook read the slot, or {@link #DOUBTFUL};
     *               {@code null} for nothing
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static void swappingValue(@Nullable Object owner, @Nullable String field, long value,
                                     @Nullable Object before) {
        if (owner != null && field != null) {
            announce(owner, field, PRIMITIVE, value, true, before);
        }
    }

    /**
     * {@link #swapping(Object, String, Object, Object)} for a slot that holds a stamp or a mark with its reference.
     *
     * @param owner  the object the slot belongs to; {@code null} is ignored
     * @param field  the slot's name within it; {@code null} is ignored
     * @param value  the object the swap would store, {@code null} included
     * @param stamp  the stamp it would store with it, a mark as 0 or 1
     * @param before what {@link #releasedSoFar} returned before the hook read the slot, or {@link #DOUBTFUL};
     *               {@code null} for nothing
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static void swappingPair(@Nullable Object owner, @Nullable String field, @Nullable Object value,
                                    int stamp, @Nullable Object before) {
        if (owner != null && field != null) {
            announce(owner, field, value == null ? NO_REFERENCE : value, stamp, false, before);
        }
    }

    @SuppressWarnings("NonAtomicVolatileUpdate") // only this thread writes its clock
    private static void announce(Object owner, String field, Object value, long bits, boolean primitive,
                                 @Nullable Object before) {
        ThreadClock me = CLOCKS.get();
        endSwap(me);
        FieldClock clock = fieldClock(me, owner, field);
        Swappers swappers = clock.swappers(primitive);
        // The value first: a reader that finds this thread in the table must find what it swaps.
        me.swaps++;
        me.swappingBits = bits;
        me.swappingAfter = before instanceof Release earlier ? earlier : null;
        me.swappingInDoubt = before == DOUBTFUL; // NOPMD CompareObjectsWithEquals - the marker itself
        me.swapping = value;
        int start = (int) (me.thread & (Swappers.SIZE - 1));
        // A full table hands on to the next, made the first time more threads swap at once (#1330).
        for (Swappers table = swappers; table != null; table = table.next()) {
            for (int i = 0; i < Swappers.SIZE; i++) {
                int at = (start + i) & (Swappers.SIZE - 1);
                if (table.compareAndSet(at, null, me)) {
                    me.swappingInto = table;
                    me.swapperSlot = at;
                    return;
                }
            }
        }
        me.swapping = null;
        me.swappingAfter = null;
    }

    /**
     * Ends the calling thread's {@link #swapping} announcement: the swap failed, or it succeeded
     * and its release has been made. Nothing when the thread announced none.
     *
     * @since 1.14.3
     */
    @API(status = Status.INTERNAL)
    public static void swapEnded() {
        endSwap(CLOCKS.get());
    }

    private static void endSwap(ThreadClock me) {
        Swappers into = me.swappingInto;
        if (into != null) {
            me.swappingInto = null;
            me.swapping = null;
            me.swappingAfter = null;
            into.set(me.swapperSlot, null);
        }
    }

    /**
     * Merges {@code theirs} into {@code me}; {@code null} is nothing to merge.
     *
     * <p>A stamp this thread merged recently is skipped by identity (#1973). A thread's clock only
     * grows between merges, by joins and its own ticks, so a stamp it already merged adds nothing,
     * and a stamp never changes once made. Without that, a guarded load under a lock whose release
     * carried thousands of threads walked the whole stamp in {@link Stamp#covers} again on every
     * load: 41% of the samples of a ClassGraph scan under {@code fields=true}. Past the
     * {@link #MAX_ENTRIES} cap a merge may drop an entry the skipped one would have put back and
     * dropped again; a retired worker's entry is left out either way.
     */
    private static void acquireStamp(ThreadClock me, @Nullable Stamp theirs) {
        if (theirs == null) {
            return;
        }
        Stamp[] merged = me.merged;
        for (Stamp seen : merged) {
            if (seen == theirs) { // NOPMD CompareObjectsWithEquals - the same immutable stamp
                return;
            }
        }
        me.current = me.current.join(theirs, me.thread);
        merged[me.nextMerged] = theirs;
        me.nextMerged = (me.nextMerged + 1) % merged.length;
    }

    /**
     * {@return the clock of {@code owner}'s volatile {@code field}, created on first use}
     *
     * <p>Through a small per-thread cache, because finding the object's clock takes a lookup key,
     * and a volatile read is the hot path a spin-wait runs in a loop. The cache holds nothing the
     * model needs: a miss costs the lookup, never an edge.
     */
    private static FieldClock fieldClock(ThreadClock me, Object owner, String field) {
        FieldClock[] cache = me.fieldClocks;
        if (cache == null) {
            cache = new FieldClock[FIELD_CLOCK_CACHE];
            me.fieldClocks = cache;
        }
        for (FieldClock clock : cache) {
            if (clock != null && clock.is(owner, field)) {
                return clock;
            }
        }
        FieldClock clock = syncClock(owner).field(field);
        cache[me.nextFieldClock] = clock;
        me.nextFieldClock = (me.nextFieldClock + 1) % FIELD_CLOCK_CACHE;
        return clock;
    }

    /** Merges {@code clock} into {@code me}, when anything has been released to it. */
    private static void acquireFrom(ThreadClock me, Clock clock) {
        acquireStamp(me, clock.get());
    }

    /**
     * Withdraws the calling thread's last {@link #release} of {@code sync}, for a hand-off that
     * turned out not to happen.
     *
     * <p>The hooks release before the operation, because the release must precede every take that
     * can return the element, and learn only afterwards whether the queue refused the offer or the
     * {@code compareAndSet} failed. A refused offer publishes nothing, so leaving its release in
     * place would order whoever later acquires the element after this thread by a hand-off that
     * never took place, and hide a race (#742).
     *
     * <p>The withdrawal is exact or it does nothing: it restores the clock {@code sync} had before
     * the release only while the clock still holds what the release installed, and only when this
     * thread has neither released again nor stamped an access since. A release another thread
     * made in between has folded this one in, and it stays, which is the old answer. So does an
     * acquire another thread made in the window between the release and the withdrawal, of an
     * element it received some other way; the window is the length of one refused call.
     *
     * @param sync the object the refused hand-off went through; {@code null} is ignored
     */
    @API(status = Status.INTERNAL)
    @SuppressWarnings("ReferenceEquality") // the same clock object, not an equal one
    public static void retract(@Nullable Object sync) {
        if (sync == null) {
            return;
        }
        ThreadClock me = CLOCKS.get();
        Clock clock = me.lastRelease;
        Stamp before = me.beforeLastRelease;
        Stamp released = me.lastReleased;
        me.forgetRelease();
        // Only an object's own clock matches here: a volatile field's release is never withdrawn.
        if (clock != null && clock == SYNC.get(new IdentityKey.Weak(sync, null))) { // NOPMD CompareObjectsWithEquals - the same clock, not an equal one
            clock.compareAndSet(released, before);
        }
    }

    /**
     * {@return an object that stands for {@code owner}'s field {@code field}: the same one for
     * every call while {@code owner} lives, and never the same one for another object or field}
     *
     * <p>For a detector that tracks a slot reached through an updater or a handle as it tracks an
     * atomic, by identity (#1275). It is the field's clock, which holds {@code owner} weakly, so
     * keying by it keeps nothing alive the program dropped.
     *
     * @param owner the object the field belongs to
     * @param field the field's name, as the release hooks name it
     * @since 1.14.4
     */
    @API(status = Status.INTERNAL)
    public static Object fieldKey(Object owner, String field) {
        return fieldClock(CLOCKS.get(), owner, field);
    }

    /**
     * Takes back the calling thread's last {@link #releaseVolatile(Object, String, long)} of
     * {@code owner}'s {@code field}, for a write that released before it stored and then did not
     * store: the lost attempt of an atomic update's compare-and-set loop (#1316).
     *
     * <p>Exact or nothing, as {@link #retract} is: the field goes back to the release before this
     * one only while this one is still its latest. Another thread's release made in between was
     * built on this one and keeps everything it published, so the loser's writes stay ordered
     * before a read of that thread's value; a release only the loser made, which the reader would
     * otherwise find by the value the winner stored too, is gone. Call it right after the lost
     * attempt, before the thread releases anything else.
     *
     * @param owner the object the field belongs to; {@code null} is ignored
     * @param field the field's name, as the release named it
     * @since 1.14.4
     */
    @API(status = Status.INTERNAL)
    @SuppressWarnings("ReferenceEquality") // the same clock object, not an equal one
    public static void withdrawVolatile(@Nullable Object owner, String field) {
        if (owner == null) {
            return;
        }
        ThreadClock me = CLOCKS.get();
        FieldClock clock = me.lastVolatileClock;
        Release installed = me.lastVolatileRelease;
        me.lastVolatileClock = null;
        me.lastVolatileRelease = null;
        if (clock != null && installed != null && clock == fieldClock(me, owner, field)) { // NOPMD CompareObjectsWithEquals - the same clock, not an equal one
            clock.withdraw(installed);
        }
    }

    /**
     * {@link #release} for one object of a batch, such as an {@code addAll}, that learns only
     * after the whole call which objects went in (#1425): the release is handed back, so
     * {@link #withdraw} can take back this one whatever the thread did since. {@link #retract}
     * cannot: it keeps only the thread's last release, and forgets that once the thread stamps an
     * access, which an element's own {@code equals} or {@code hashCode} does inside the call.
     *
     * @param sync the object the hand-off goes through, compared by identity; {@code null} is
     *             ignored
     * @return the release, or {@code null} when it changed nothing and there is nothing to take
     *         back
     * @since 1.14.4
     */
    @API(status = Status.INTERNAL)
    @SuppressWarnings("ReferenceEquality") // the same clock object, not an equal one
    public static @Nullable Withdrawable releaseWithdrawable(@Nullable Object sync) {
        if (sync == null) {
            return null;
        }
        ThreadClock me = CLOCKS.get();
        Clock clock = syncClock(sync);
        releaseInto(me, clock);
        if (me.lastRelease != clock) { // NOPMD CompareObjectsWithEquals - the same clock, not an equal one
            return null;
        }
        Stamp released = me.lastReleased;
        return released == null ? null : new Withdrawable(clock, me.beforeLastRelease, released);
    }

    /**
     * Takes back a release {@link #releaseWithdrawable} made, for an object the batch did not
     * hand over after all (#1425).
     *
     * <p>Exact or nothing, as {@link #retract} is: the object's clock goes back to what it held
     * before the release only while it still holds what the release installed. A release another
     * thread made since has folded this one in, and it stays.
     *
     * @param release what {@link #releaseWithdrawable} returned; {@code null} is ignored
     * @since 1.14.4
     */
    @API(status = Status.INTERNAL)
    public static void withdraw(@Nullable Withdrawable release) {
        if (release != null) {
            release.clock.compareAndSet(release.released, release.before);
        }
    }

    /**
     * One release {@link #withdraw} can take back: the clock it changed, what that clock held
     * before, and what the release installed (#1425).
     */
    @API(status = Status.INTERNAL)
    public static final class Withdrawable {

        private final Clock clock;

        private final @Nullable Stamp before;

        private final Stamp released;

        private Withdrawable(Clock clock, @Nullable Stamp before, Stamp released) {
            this.clock = clock;
            this.before = before;
            this.released = released;
        }
    }

    /**
     * Declares that the calling thread has received what earlier {@link #release} calls on
     * {@code sync} published.
     *
     * <p>Call it where the program makes the matching acquire: after reading the volatile field
     * and seeing the value the writer stored, after a successful take, after {@code await}
     * returned. Calling it earlier, before the value was actually observed, can order accesses
     * the program does not order, and would hide a race.
     *
     * @param sync the object the hand-off goes through; {@code null} or an object nobody released
     *             is ignored
     */
    public static void acquire(@Nullable Object sync) {
        if (sync == null) {
            return;
        }
        SyncClock clock = SYNC.get(new IdentityKey.Weak(sync, null));
        if (clock != null) {
            acquireFrom(CLOCKS.get(), clock);
        }
    }

    /**
     * {@return everything the calling thread did so far, for a hand-off that carries its own
     * clock}
     *
     * <p>The release half of a hand-off with no object both sides can name when it happens: a
     * task submitted to an executor, where the agent's wrapper carries the stamp to the thread
     * that runs the task, and back to the thread that gets its result (#741). The stamp covers
     * every access the thread recorded before this call and none after it, as a {@link #release}
     * does. Allocation-free: it is the thread's current snapshot.
     */
    @API(status = Status.INTERNAL)
    public static Stamp handOff() {
        ThreadClock me = CLOCKS.get();
        // A release of its own, which ends the window in which the last one could be withdrawn.
        me.forgetRelease();
        me.published = true;
        return me.current;
    }

    /**
     * The acquire half of {@link #handOff}: the calling thread receives what {@code stamp}
     * covers.
     *
     * <p>Call it where the program makes the matching acquire: when the handed task starts to run,
     * or after the get that observed it finish.
     *
     * @param stamp what {@link #handOff} returned on the other side; {@code null} is ignored
     */
    @API(status = Status.INTERNAL)
    public static void receive(@Nullable Stamp stamp) {
        acquireStamp(CLOCKS.get(), stamp);
    }

    /**
     * {@return everything {@link #release} calls on {@code sync} have published by now, {@code null} for none}
     * For a hand-off through a chain of objects: {@link #receive} of it is what {@link #acquire} does.
     *
     * @param sync the object the hand-off goes through, compared by identity; {@code null} for none
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL, since = "1.17.0")
    public static @Nullable Stamp released(@Nullable Object sync) {
        SyncClock clock = sync == null ? null : SYNC.get(new IdentityKey.Weak(sync, null));
        return clock == null ? null : clock.get();
    }

    /**
     * {@return a stamp that covers both, {@code null} when neither is one} One of the two when it covers the other.
     *
     * @param one   a stamp, or {@code null}
     * @param other a stamp, or {@code null}
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL, since = "1.17.0")
    public static @Nullable Stamp merged(@Nullable Stamp one, @Nullable Stamp other) {
        if (one == null || other == null) {
            return one == null ? other : one;
        }
        return one.join(other, NO_OWNER);
    }

    /**
     * {@link #handOff} for a task being submitted. The stamp also names this one submission: it counts
     * the calling thread one step past its last launch, so who knows of that one does not seem to know
     * of this (#2262).
     *
     * @return the stamp for {@link #taskStarting}
     */
    @API(status = Status.INTERNAL)
    public static Stamp taskSubmitted() {
        current();
        return handOff();
    }

    /**
     * {@link #receive} for a task that starts to run on the calling thread: {@code submitted} is also
     * its {@link #launch}, until {@link #taskEnding}.
     *
     * @param submitted what {@link #taskSubmitted} returned where the task was submitted
     * @return the launch of what the thread was running, for {@link #taskEnding}
     */
    @API(status = Status.INTERNAL)
    public static @Nullable Stamp taskStarting(@Nullable Stamp submitted) {
        ThreadClock me = CLOCKS.get();
        Stamp outer = me.launch;
        me.launch = submitted;
        acquireStamp(me, submitted);
        return outer;
    }

    /**
     * {@link #handOff} for a task that ends on the calling thread. What the thread runs next was not
     * launched by that task's submission.
     *
     * @param outer what {@link #taskStarting} returned for the task
     * @return everything the task did, for the thread that gets its result
     */
    @API(status = Status.INTERNAL)
    public static Stamp taskEnding(@Nullable Stamp outer) {
        CLOCKS.get().launch = outer;
        return handOff();
    }

    /**
     * {@return what the thread that launched the calling thread's current work had done by then: started
     * its thread, or submitted its task} {@code null} when the launch is unknown, as for a runner's
     * worker or a task unwoven code submitted. One launch has one stamp, by identity, and a stamp that
     * covers it was taken by a thread that knew of the launch.
     */
    static @Nullable Stamp launch() {
        return CLOCKS.get().launch;
    }

    /**
     * Declares that {@code child} will start after everything the calling thread did so far, as
     * {@link Thread#start()} guarantees.
     *
     * <p>Call it before {@code child.start()}. Once the child runs, its accesses are ordered after
     * the parent's accesses recorded before this call, and not after the parent's later ones.
     *
     * @param child the thread about to be started; {@code null} is ignored
     */
    public static void fork(@Nullable Thread child) {
        if (child == null) {
            return;
        }
        ThreadClock me = CLOCKS.get();
        if (me.published) {
            // One launch, one count: who knows of an earlier launch must not seem to know of this (#2262).
            me.current = me.current.tick(me.thread);
        }
        FORKS.merge(child, me.current, (earlier, later) -> earlier.join(later, NO_OWNER));
        me.published = true;
    }

    /**
     * Declares that {@code child} has finished and the calling thread has joined it, as a
     * returned {@link Thread#join()} guarantees.
     *
     * <p>Call it after {@code child.join()} returns. A thread that is still alive is ignored: its
     * later accesses would otherwise read as ordered before the caller's, which they are not.
     *
     * @param child the thread that was joined; {@code null} is ignored
     */
    public static void join(@Nullable Thread child) {
        if (child == null || child.isAlive()) {
            return;
        }
        ThreadClock theirs = THREADS.get(child);
        if (theirs == null) {
            return;
        }
        ThreadClock me = CLOCKS.get();
        me.current = me.current.join(theirs.current, me.thread);
    }

    /**
     * Retires a thread of a round that has finished (#1857): stamps built from now on leave its
     * entry out. Only the runner calls this, at the start of a later round of the same run, for a
     * worker that has ended or a thread a body started that ended before the round opened
     * (#1861); the run's detectors never pair that thread's accesses with anything built after it.
     * Stamps already built keep the entry.
     *
     * @param threads the ids of the ended threads
     */
    @API(status = Status.INTERNAL)
    public static void retire(long... threads) {
        synchronized (RETIRING) {
            RetiredIds ids = retired;
            if (!ids.fits(threads.length)) {
                ids = ids.rebuilt(RetiredIds.NOTHING, threads.length);
            }
            for (long thread : threads) {
                ids.add(thread);
            }
            retired = ids;
            retiredCount = ids.size();
        }
    }

    /**
     * Forgets retirements once their run has ended, so the set holds the running runs' threads.
     *
     * @param threads the ids passed to {@link #retire}
     */
    @API(status = Status.INTERNAL)
    public static void unretire(long... threads) {
        synchronized (RETIRING) {
            long[] gone = threads.clone();
            Arrays.sort(gone);
            RetiredIds kept = retired.rebuilt(gone, 0);
            retired = kept;
            retiredCount = kept.size();
        }
    }

    /** {@return whether {@code thread}'s entry may be left out of a new stamp, never {@code keep}'s} */
    private static boolean retired(long thread, long keep) {
        return thread != keep && retiredCount > 0 && retired.contains(thread);
    }

    /**
     * {@return the calling thread's clock, to stamp an access with}
     *
     * <p>For the library's record paths, not for tests: the snapshot is immutable and only changes
     * at a synchronization event, so stamping allocates nothing except on the first access after a
     * release.
     */
    @API(status = Status.INTERNAL)
    public static Stamp current() {
        return CLOCKS.get().stamp();
    }

    /**
     * The calling thread's clock, for a caller on that thread that asks at every field access and keeps
     * this rather than have each question look the thread up again (#1798).
     *
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public interface OfThread {

        /** {@return what {@link HappensBefore#current} answers} */
        Stamp stamp();
    }

    /**
     * {@return the calling thread's clock, to be used on this thread only; a thread keeps one for life}
     *
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static OfThread ofThread() {
        return CLOCKS.get();
    }

    /**
     * {@return the current harness round token, for an event to carry from where it was published}
     *
     * <p>The harness orders its rounds: every access of one round happens before every access of
     * the next. A detector marks each round start with {@link #nextRound()}, and an access stamped
     * with the token current when it happened belongs to the round that token started, however
     * late a consumer on another thread gets to it. Tokens are process-wide and only grow; each
     * detector maps the ones it started to its own round numbers. A worker reads the token after
     * the runner's submission that started its round and before the latch that ends it, so it
     * always reads its own round's token or one another run started since.
     */
    @API(status = Status.INTERNAL)
    public static long round() {
        return ROUNDS.get();
    }

    /** {@return a new round token, strictly greater than every earlier one} */
    static long nextRound() {
        return ROUNDS.incrementAndGet();
    }

    /**
     * {@return whether handing an element through {@code container} orders the hand-off}
     *
     * <p>True for the containers whose contract says so: the {@code java.util.concurrent}
     * collections and atomics, including any implementation of {@code BlockingQueue} or
     * {@code ConcurrentMap}, whose interfaces promise the memory consistency effect, and the
     * synchronized wrappers and legacy synchronized collections. An {@code ArrayDeque} or a
     * {@code HashMap} promises nothing, and an element passed through one is not ordered. A
     * commons-pool2 {@code GenericObjectPool}, {@code GenericKeyedObjectPool} or
     * {@code SoftReferenceObjectPool}, or a subclass or shaded copy, hands a returned object to its
     * next borrower through a lock (#1983, #2121).
     *
     * @param container the queue, map or slot the element went through
     */
    @API(status = Status.INTERNAL)
    public static boolean publishesElements(@Nullable Object container) {
        if (container == null) {
            return false;
        }
        if (container instanceof java.util.concurrent.BlockingQueue
                || container instanceof ConcurrentMap
                || container instanceof java.util.Hashtable
                || container instanceof java.util.Vector) {
            return true;
        }
        String type = container.getClass().getName();
        return type.startsWith("java.util.concurrent.")
                || type.startsWith("java.util.Collections$Synchronized")
                || OBJECT_POOLS.get(container.getClass());
    }

    /**
     * Whether a class is, or extends, commons-pool2's {@code GenericObjectPool},
     * {@code GenericKeyedObjectPool} or {@code SoftReferenceObjectPool}, matched by the tail of the
     * name so a shaded copy counts (#1983, #2121), and so does Tomcat's repackaged copy,
     * {@code org.apache.tomcat.dbcp.pool2.impl}, which has no {@code commons} segment (#2140).
     *
     * <p>The generic pools keep their idle objects in a {@code LinkedBlockingDeque}, one per key for
     * the keyed pool, and the soft reference pool lends and takes back in {@code synchronized}
     * methods, so a returned object reaches the next borrower through a lock, which orders the
     * hand-off. The answer is
     * computed once per class; a lookup after that allocates nothing.
     */
    private static final ClassValue<Boolean> OBJECT_POOLS = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            for (Class<?> c = type; c != null; c = c.getSuperclass()) {
                if (isPoolClassName(c.getName())) {
                    return Boolean.TRUE;
                }
            }
            return Boolean.FALSE;
        }
    };

    /**
     * {@return whether {@code name} is one of the commons-pool2 pools whose lending this class
     * trusts}, by the tail of the name, so shaded and repackaged copies count; also asks whether a
     * stack frame is inside such a pool's own call (PooledObjectUseAfterReturnDetector, #2183)
     *
     * @param name a binary class name
     */
    static boolean isPoolClassName(String name) {
        return name.endsWith(".pool2.impl.GenericObjectPool")
                || name.endsWith(".pool2.impl.GenericKeyedObjectPool")
                || name.endsWith(".pool2.impl.SoftReferenceObjectPool");
    }

    /**
     * {@return whether {@code className} names one of the pools whose lending this class trusts}
     * ({@link #isPoolClassName}), for a stack frame: {@code AgentPoolHooks} asks it of the frame
     * a factory callback runs under (#2141).
     *
     * @param className a binary class name
     */
    @API(status = Status.INTERNAL)
    public static boolean isTrustedPool(String className) {
        return isPoolClassName(className);
    }

    /**
     * {@return how many loans {@code pool} says it has made, or -1 when it does not say} (#2217)
     *
     * @param pool a pool this class trusts
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static long loansMade(Object pool) {
        return PoolLeases.loansMade(pool);
    }

    /**
     * {@return whether {@code pool} may have lent {@code pooled} since it had made {@code loansBefore}
     * loans} {@code true} as well when it cannot be asked. {@code AgentPoolHooks} asks it of an object a
     * woven override returned (#2217).
     *
     * @param pool        a pool this class trusts
     * @param pooled      the object, by identity
     * @param loansBefore what {@link #loansMade} said when the override was entered
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static boolean mayHaveLent(Object pool, Object pooled, long loansBefore) {
        return PoolLeases.mayHaveLent(pool, pooled, loansBefore);
    }

    /**
     * {@return whether {@code pool} lends as one of the pools {@link #publishesElements} trusts}
     *
     * <p>For a {@code borrowObject} or {@code returnObject} typed by commons-pool2's
     * {@code ObjectPool} or {@code KeyedObjectPool} interface, or by {@code BaseObjectPool}, which
     * may reach any implementation (#2121). True only when the object's class is, or extends, one of
     * those pools and no class on the way declares a {@code borrowObject} or {@code returnObject}
     * of its own: an override may lend without the pool's lock, which is why the weaver refuses a
     * call typed by such a subclass (#2121 review). Stricter than the weaver, which looks for the
     * called method's exact descriptor: an override of either method refuses both, which can only
     * keep a finding. Computed once per class.
     *
     * @param pool the object the call was made on
     */
    @API(status = Status.INTERNAL)
    public static boolean lendsAsAPool(@Nullable Object pool) {
        return pool != null && POOL_LENDERS.get(pool.getClass());
    }

    private static final ClassValue<Boolean> POOL_LENDERS = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            for (Class<?> c = type; c != null; c = c.getSuperclass()) {
                if (isPoolClassName(c.getName())) {
                    return Boolean.TRUE;
                }
                try {
                    for (java.lang.reflect.Method method : c.getDeclaredMethods()) {
                        String name = method.getName();
                        if ("borrowObject".equals(name) || "returnObject".equals(name)) {
                            return Boolean.FALSE;
                        }
                    }
                } catch (SecurityException | LinkageError unreadable) {
                    return Boolean.FALSE; // a class whose methods cannot be read is no confirmed pool
                }
            }
            return Boolean.FALSE;
        }
    };

    /**
     * {@return whether the access stamped {@code earlier} on {@code earlierThread} happens before
     * the one stamped {@code later} on {@code laterThread}}
     *
     * <p>Two accesses on one thread are ordered by program order. Across threads the answer needs
     * both stamps, and a stamp that does not know its own thread, which is what an access recorded
     * on another thread's behalf carries, orders nothing.
     */
    static boolean ordered(long earlierThread, @Nullable Stamp earlier,
                           long laterThread, @Nullable Stamp later) {
        if (earlierThread == laterThread) {
            return true;
        }
        if (earlier == null || later == null) {
            return false;
        }
        int own = earlier.countOf(earlierThread);
        return own > 0 && later.countOf(earlierThread) >= own;
    }

    /** An access as the model sees it: who made it, whether it wrote, and its stamp. */
    interface Access {

        /** {@return the thread that made the access} */
        long orderThread();

        /** {@return whether the access was a write} */
        boolean orderWrite();

        /** {@return the stamp taken on the accessing thread, {@code null} when none was} */
        @Nullable Stamp orderStamp();
    }

    /**
     * {@return whether every conflicting pair of accesses in {@code trace} is ordered}
     *
     * <p>{@code trace} must be in an order consistent with happens-before, which the record paths
     * give: an access is appended before its thread's next release and after its thread's last
     * acquire. Two accesses conflict when they come from different threads and at least one
     * writes; with {@code readsConflict} false only two writes do, which is the rule for a volatile
     * field, whose reads are synchronization rather than data races.
     *
     * <p>The FastTrack check: each access against the last write and each write against the latest
     * read per thread since that write. Transitivity of the clocks makes that enough to find an
     * unordered pair whenever one exists, in time linear in the trace.
     *
     * @param trace         one field's accesses, in record order
     * @param readsConflict whether a read and a write conflict
     */
    static boolean everyConflictOrdered(List<? extends Access> trace, boolean readsConflict) {
        Access lastWrite = null;
        Map<Long, Access> readsSinceWrite = new HashMap<>();
        for (Access access : trace) {
            boolean write = access.orderWrite();
            if ((write || readsConflict) && lastWrite != null && !ordered(lastWrite, access)) {
                return false;
            }
            if (write) {
                for (Access read : readsSinceWrite.values()) {
                    if (!ordered(read, access)) {
                        return false;
                    }
                }
                lastWrite = access;
                readsSinceWrite.clear();
            } else if (readsConflict) {
                readsSinceWrite.put(access.orderThread(), access);
            }
        }
        return true;
    }

    private static boolean ordered(Access earlier, Access later) {
        return ordered(earlier.orderThread(), earlier.orderStamp(),
                later.orderThread(), later.orderStamp());
    }

    /** {@return the clock of {@code sync}, created empty on first use} */
    private static SyncClock syncClock(Object sync) {
        for (Reference<?> gone = COLLECTED.poll(); gone != null; gone = COLLECTED.poll()) {
            SYNC.remove(gone);
        }
        SyncClock clock = SYNC.get(new IdentityKey.Weak(sync, null));
        if (clock != null) {
            return clock;
        }
        return SYNC.computeIfAbsent(new IdentityKey.Weak(sync, COLLECTED), SyncClock::new);
    }

    /**
     * {@return whether two field names name the same field of one object}: equal, or one is a
     * dot-separated suffix of the other. Allocation-free.
     *
     * <p>A suffix, not the simple name: the agent names a field by its declaring class, so
     * {@code com.example.Sub.ready} and {@code com.example.Base.ready} are a subclass field and
     * the superclass field it shadows, two fields with two clocks (#813). A caller of the manual
     * methods may name the field less fully, {@code ready} or {@code Sub.ready}, and still meets
     * the agent's name for it.
     */
    static boolean sameField(String one, String other) {
        if (one.length() == other.length()) {
            return one.equals(other);
        }
        return one.length() > other.length() ? endsWithField(one, other) : endsWithField(other, one);
    }

    /**
     * {@return a hash of the part of {@code field} after its last dot, all of it when it has none}
     *
     * <p>Equal for any two names {@link #sameField} accepts, since a dot-separated suffix ends in
     * the same simple name, so a lock's field list rejects a name whose hash differs without
     * comparing the strings. Agent names share long package prefixes, and comparing every one
     * on every guarded load was a third of a {@code fields=true} run's time (#2056).
     * Allocation-free.
     */
    static int simpleNameHash(String field) {
        int hash = 0;
        for (int i = field.lastIndexOf('.') + 1; i < field.length(); i++) {
            hash = 31 * hash + field.charAt(i);
        }
        return hash;
    }

    /** {@return whether {@code longer} ends with a dot followed by {@code shorter}} */
    private static boolean endsWithField(String longer, String shorter) {
        int at = longer.length() - shorter.length();
        return longer.charAt(at - 1) == '.' && longer.startsWith(shorter, at);
    }

    /** A vector clock that releases merge into and acquires read, replaced on every change. */
    private abstract static class Clock {

        private static final AtomicReferenceFieldUpdater<Clock, Stamp> STAMP =
                AtomicReferenceFieldUpdater.newUpdater(Clock.class, Stamp.class, "stamp");

        /** What has been released to this clock, {@code null} before the first release. */
        private volatile @Nullable Stamp stamp;

        final @Nullable Stamp get() {
            return stamp;
        }

        final boolean compareAndSet(@Nullable Stamp expected, @Nullable Stamp update) {
            return STAMP.compareAndSet(this, expected, update);
        }
    }

    /**
     * A synchronization object's clock, which {@link #release} and {@link #acquire} use, and the
     * separate clocks of its volatile fields, which {@link #releaseVolatile} and the volatile
     * acquires use (#742).
     */
    private static final class SyncClock extends Clock {

        private static final AtomicReferenceFieldUpdater<SyncClock, FieldClock> FIELDS =
                AtomicReferenceFieldUpdater.newUpdater(SyncClock.class, FieldClock.class, "fields");

        /** The key this clock is stored under, which knows the object while it lives. */
        final IdentityKey.Weak key;

        /** The object's volatile fields used so far, newest first; only ever prepended to. */
        private volatile @Nullable FieldClock fields;

        SyncClock(IdentityKey.Weak key) {
            this.key = key;
        }

        @SuppressWarnings("rawtypes")
        private static final AtomicReferenceFieldUpdater<SyncClock, ConcurrentMap> ELEMENTS =
                AtomicReferenceFieldUpdater.newUpdater(SyncClock.class, ConcurrentMap.class, "elements");

        /**
         * An array's element clocks, by index; {@code null} until the first. Kept apart from
         * {@link #fields}, which is walked on every lookup: an array of N elements made N entries,
         * so reading each element once took time in N squared, 77 s for 80,000 (#1848).
         */
        @SuppressWarnings("rawtypes")
        private volatile @Nullable ConcurrentMap elements;

        /**
         * {@return whether {@code field} names an array element} An element's clock is kept under its
         * index ({@code ReferenceSlots.element}), and no field name starts with a digit or a minus.
         */
        private static boolean isElement(String field) {
            if (field.isEmpty()) {
                return false;
            }
            char first = field.charAt(0);
            return (first >= '0' && first <= '9') || first == '-';
        }

        @SuppressWarnings("unchecked")
        private @Nullable ConcurrentMap<String, FieldClock> elements() {
            return elements;
        }

        /** {@return the clock of {@code field}, or {@code null} while nobody has used it} */
        @Nullable FieldClock find(String field) {
            return find(field, simpleNameHash(field));
        }

        /** {@link #find(String)} with the field's {@link #simpleNameHash} already known. */
        @Nullable FieldClock find(String field, int hash) {
            if (isElement(field)) {
                ConcurrentMap<String, FieldClock> byIndex = elements();
                return byIndex == null ? null : byIndex.get(field);
            }
            FieldClock head = fields;
            FieldIndex indexed = index;
            FieldClock stop = indexed == null ? null : indexed.head;
            int walked = 0;
            // Up to the indexed part, by identity: the index holds that node and all after it.
            for (FieldClock clock = head; clock != stop && clock != null; clock = clock.next) { // NOPMD CompareObjectsWithEquals
                if (clock.nameHash == hash && sameField(clock.field, field)) {
                    indexIfLong(walked, head);
                    return clock;
                }
                walked++;
            }
            indexIfLong(walked, head);
            return indexed == null ? null : indexed.find(field, hash);
        }

        private void indexIfLong(int walked, @Nullable FieldClock head) {
            if (walked >= FieldIndex.FROM && head != null) {
                // Racing builders each publish an index of some head of the same list, and every
                // one is valid: the list is only prepended to, so a walk from any later head
                // reaches it.
                index = new FieldIndex(head);
            }
        }

        /**
         * A hashed copy of {@link #fields} from {@code head} down, built once a lookup has walked
         * {@link FieldIndex#FROM} fields not in it, {@code null} before (#1973). A lock held around a whole
         * library's work collects every field stored under it: ClassGraph's scan put 43 on one,
         * and with {@code fields=true} every plain reference load under the lock looked its field
         * up there, 4.7 billion lookups in 250 s at 11 fields walked each. Built only for a long
         * list, so an object with a few fields pays nothing.
         */
        private volatile @Nullable FieldIndex index;

        /** Open addressing by {@link FieldClock#nameHash}, newest first within a probe run. */
        private static final class FieldIndex {

            /** The list length from which a lookup builds an index. */
            static final int FROM = 8;

            final FieldClock head;

            private final @Nullable FieldClock[] table;

            FieldIndex(FieldClock head) {
                int count = 0;
                for (FieldClock clock = head; clock != null; clock = clock.next) {
                    count++;
                }
                FieldClock[] slots = new FieldClock[Integer.highestOneBit(count * 2 + 1) << 1];
                int mask = slots.length - 1;
                // Newest first, as the list is: names sameField accepts share a simple-name hash,
                // so they share a probe run, and the newest is met first there, as in the walk.
                for (FieldClock clock = head; clock != null; clock = clock.next) {
                    int slot = mix(clock.nameHash) & mask;
                    while (slots[slot] != null) {
                        slot = (slot + 1) & mask;
                    }
                    slots[slot] = clock;
                }
                this.head = head;
                this.table = slots;
            }

            @Nullable FieldClock find(String field, int hash) {
                int mask = table.length - 1;
                for (int slot = mix(hash) & mask; ; slot = (slot + 1) & mask) {
                    FieldClock clock = table[slot];
                    if (clock == null) {
                        return null;
                    }
                    if (clock.nameHash == hash && sameField(clock.field, field)) {
                        return clock;
                    }
                }
            }

            private static int mix(int hash) {
                return hash ^ (hash >>> 16);
            }
        }

        /**
         * {@return the clock of {@code field}, created on first use}
         *
         * <p>Lock-free: the recording threads are the racing threads, and a monitor here would
         * serialize them.
         */
        FieldClock field(String field) {
            if (isElement(field)) {
                return element(field);
            }
            for (;;) {
                FieldClock seen = fields;
                // Reads the head again, which is at least as new as seen: a name found there is
                // the field's clock, and one missing from it is missing from seen too.
                FieldClock found = find(field, simpleNameHash(field));
                if (found != null) {
                    return found;
                }
                FieldClock created = new FieldClock(this, field, seen);
                if (FIELDS.compareAndSet(this, seen, created)) {
                    return created;
                }
            }
        }

        /** {@return the clock of the element at {@code index}, created on first use} */
        private FieldClock element(String index) {
            ConcurrentMap<String, FieldClock> byIndex = elements();
            while (byIndex == null) {
                ConcurrentMap<String, FieldClock> fresh = new ConcurrentHashMap<>();
                byIndex = ELEMENTS.compareAndSet(this, null, fresh) ? fresh : elements();
            }
            FieldClock found = byIndex.get(index);
            if (found != null) {
                return found;
            }
            FieldClock created = new FieldClock(this, index, null);
            FieldClock raced = byIndex.putIfAbsent(index, created);
            return raced != null ? raced : created;
        }
    }

    /**
     * The clock of one volatile field of one object: what its writes published, with the value
     * each write stored, so a read takes what the write it saw published (#742).
     */
    private static final class FieldClock extends CounterKind {

        private static final AtomicReferenceFieldUpdater<FieldClock, Release> LATEST =
                AtomicReferenceFieldUpdater.newUpdater(FieldClock.class, Release.class, "latest");

        private static final AtomicReferenceFieldUpdater<FieldClock, Swappers> SWAPPERS =
                AtomicReferenceFieldUpdater.newUpdater(FieldClock.class, Swappers.class, "swappers");

        private static final AtomicReferenceFieldUpdater<FieldClock, LeftWindow> LEFT =
                AtomicReferenceFieldUpdater.newUpdater(FieldClock.class, LeftWindow.class, "left");

        private static final AtomicReferenceFieldUpdater<FieldClock, AgedReleases> AGED =
                AtomicReferenceFieldUpdater.newUpdater(FieldClock.class, AgedReleases.class, "aged");

        final SyncClock owner;

        final String field;

        /** {@link #simpleNameHash} of {@link #field}, to reject a lookup without comparing names. */
        final int nameHash;

        /** The field its object had seen before this one, or {@code null}. */
        final @Nullable FieldClock next;

        /** The last release of the field, {@code null} before the first; replaced, never mutated. */
        private volatile @Nullable Release latest;

        /** The threads swapping into the field right now; {@code null} until the first swap. */
        private volatile @Nullable Swappers swappers;

        /**
         * Whether a lock's guarded hand-off releases to this field ({@link
         * HappensBefore#releaseGuarded}); set once, never cleared.
         */
        volatile boolean guarded;

        /**
         * For a guarded field, the last release of each object that has left the window, by the
         * object; {@code null} until the first leaves (#1753).
         */
        private volatile @Nullable AgedReleases aged;

        /**
         * For a swapped reference slot, the releases that last left the window; {@code null} until
         * the first leaves (#1331).
         */
        private volatile @Nullable LeftWindow left;

        FieldClock(SyncClock owner, String field, @Nullable FieldClock next) {
            this.owner = owner;
            this.field = field;
            this.nameHash = simpleNameHash(field);
            this.next = next;
        }

        /**
         * Merges {@code mine} into what the field published, as the release of a write of
         * {@code value}, or of the object {@code stored} when {@code reference}. Lock-free, for
         * the reason {@link SyncClock#field} gives.
         */
        @Nullable Release release(Stamp mine, long value, boolean known, @Nullable Object stored,
                                  boolean reference) {
            for (;;) {
                Release seen = latest;
                Release next = seen == null
                        ? new Release(mine, value, known, stored, reference, null)
                        : seen.then(mine, value, known, stored, reference);
                if (next == seen) { // NOPMD CompareObjectsWithEquals - then returns its receiver when nothing changed
                    return null;
                }
                if (LATEST.compareAndSet(this, seen, next)) {
                    Release dropped = next.trim(kept());
                    // A guarded field's take, and a swapped slot's late read (#1331), look for an
                    // object's release after it left the window.
                    if (dropped != null && (guarded || swappers != null)) {
                        ageFrom(dropped, kept());
                    }
                    return next;
                }
            }
        }

        /**
         * Puts the field back to the release before {@code installed} while {@code installed} is
         * still its latest, for {@link HappensBefore#withdrawVolatile} (#1316). A release made
         * since has folded {@code installed} into its own clock, and nothing is withdrawn then.
         */
        void withdraw(Release installed) {
            LATEST.compareAndSet(this, installed, installed.previous);
        }

        /** {@return the table of threads swapping into the field, created on first use} */
        Swappers swappers(boolean ofPrimitives) {
            Swappers table = swappers;
            if (table != null) {
                return table;
            }
            Swappers created = new Swappers(ofPrimitives);
            if (SWAPPERS.compareAndSet(this, null, created)) {
                return created;
            }
            // Lost the race to create it: one table per field, the winner's.
            Swappers theirs = swappers;
            return theirs == null ? created : theirs;
        }

        /**
         * Waits for every announced swap of {@code value}, with {@code stamp}, into the field to end, for at most
         * {@link Swappers#WAIT_NANOS} in all. {@return the clock of a thread whose swap was still
         * announced when the wait ran out, {@code null} when every swap ended or that one was {@link #DOUBTFUL}}
         *
         * <p>A swap lasts a store and a release, so the wait is a few spins unless the swapping
         * thread lost its processor in between, which is what the bound is for (#1328). The clock
         * is read before the announcement is checked once more, so it is one the thread had while
         * it was announced: no later than the release it has yet to make (#1334).
         *
         * <p>Only for the attempt under way: a thread that tries again and again, and fails, does not hold up
         * whoever reads the value it would store. A hook reads what its own swap will find before it announces, so
         * two threads never wait for each other.
         */
        // ReferenceEquality: the object read, and the thread that announced it. ThreadPriorityCheck:
        // the yield is a bounded spin's back-off, and nothing relies on the scheduler honouring it.
        @SuppressWarnings({"ReferenceEquality", "ThreadPriorityCheck"})
        @Nullable Stamp awaitSwapOf(Object value, long bits, ThreadClock me) {
            Swappers table = swappers;
            if (table == null) {
                return null;
            }
            long deadline = 0L;
            for (Swappers link = table; link != null; link = link.overflow) {
                for (int i = 0; i < Swappers.SIZE; i++) {
                    ThreadClock swapper = link.get(i);
                    if (swapper == null || swapper == me) { // NOPMD CompareObjectsWithEquals - identity is the point
                        continue;
                    }
                    int attempt = swapper.swaps;
                    int spins = 0;
                    while (swapper.isSwapping(attempt, value, bits) && link.get(i) == swapper) { // NOPMD CompareObjectsWithEquals - identity is the point
                        spins++;
                        if (spins < Swappers.SPINS) {
                            Thread.onSpinWait();
                            continue;
                        }
                        if (deadline == 0L) {
                            deadline = System.nanoTime() + Swappers.WAIT_NANOS;
                        } else if (System.nanoTime() - deadline > 0L) {
                            Stamp announced = swapper.current;
                            boolean other = swapper.swappingInDoubt || releasedAfter(swapper.swappingAfter, value, bits);
                            return swapper.isSwapping(attempt, value, bits) && link.get(i) == swapper // NOPMD CompareObjectsWithEquals - identity is the point
                                    && !other ? announced : null;
                        }
                        Thread.yield();
                    }
                }
            }
            return null;
        }

        /**
         * {@return whether a store of what is announced as {@code value} and {@code bits} was released after
         * {@code before}} A swap is announced once its thread has seen the slot hold something else, so whoever reads
         * the value afterwards reads the announced store, unless another one of the same value came in between.
         */
        @SuppressWarnings("ReferenceEquality") // the very release
        private boolean releasedAfter(@Nullable Release before, Object value, long bits) {
            boolean reference = value != PRIMITIVE; // NOPMD CompareObjectsWithEquals - identity is the point
            Object stored = !reference || value == NO_REFERENCE ? null : value; // NOPMD CompareObjectsWithEquals - identity is the point
            long released = reference ? pair(stored, (int) bits) : bits;
            for (Release release = latest; release != null && release != before; release = release.previous) { // NOPMD CompareObjectsWithEquals - identity is the point
                if (release.matches(released, stored, reference)) {
                    return true;
                }
            }
            return false;
        }

        /** {@return whether a thread other than {@code me} announces a swap of {@code value} into the field} */
        @SuppressWarnings("ReferenceEquality") // the very clock
        boolean isBeingSwappedIn(Object value, long bits, ThreadClock me) {
            for (Swappers link = swappers; link != null; link = link.overflow) {
                for (int i = 0; i < Swappers.SIZE; i++) {
                    ThreadClock swapper = link.get(i);
                    if (swapper != null && swapper != me && swapper.isSwapping(swapper.swaps, value, bits)) { // NOPMD CompareObjectsWithEquals - identity is the point
                        return true;
                    }
                }
            }
            return false;
        }

        /**
         * Keeps {@code dropped}, a release that just left the window, and any older one a trim
         * racing this one left linked behind it, oldest first, at most {@code depth} of them. Two
         * releases trimming at once can each cut one link, and the one whose walk meets the
         * other's cut returns nothing, so the release past that cut is kept only by this walk
         * (#1331).
         */
        private void ageFrom(Release dropped, int depth) {
            Release older = dropped.previous;
            if (older != null && depth > 1) {
                ageFrom(older, depth - 1);
            }
            age(dropped);
        }

        /**
         * Keeps {@code dropped}, a release that just left the window. A guarded field keeps it
         * under the object it stored, so a take of that object under the lock still finds it
         * (#1753): an object stored under a lock is the one a later take under it returns,
         * however many other objects the lock saw in between, unlike a volatile read, which
         * returns the latest value. A swapped reference slot keeps its last
         * {@value LeftWindow#SIZE} in a ring (#1331): a read returned the latest value, but on a
         * busy slot more swaps than the window holds can complete before its lookup.
         */
        private void age(Release dropped) {
            Object stored = dropped.reference ? dropped.get() : null;
            if (stored == null) {
                return;
            }
            if (guarded) {
                AgedReleases table = aged;
                if (table == null) {
                    AGED.compareAndSet(this, null, new AgedReleases());
                    table = aged;
                }
                if (table != null) {
                    table.put(stored, dropped);
                }
            }
            if (swappers != null) {
                LeftWindow ring = left;
                if (ring == null) {
                    LEFT.compareAndSet(this, null, new LeftWindow());
                    ring = left;
                }
                if (ring != null) {
                    ring.add(dropped);
                }
            }
        }

        /**
         * {@return what the latest release that stored {@code read}, as {@code value}, published
         * among the swapped slot's releases that last left the window; {@code null} for none}
         */
        @Nullable Stamp leftPublishedBy(long value, Object read) {
            LeftWindow ring = left;
            return ring == null ? null : ring.publishedBy(value, read);
        }

        /**
         * {@return what the last release that stored {@code read}, as {@code value}, published
         * once it left the window; {@code null} for none}
         */
        @Nullable Stamp agedPublishedBy(long value, Object read) {
            AgedReleases table = aged;
            Release release = table == null ? null : table.get(read, value);
            return release != null && release.refersTo(read)
                    ? release.stamp : null;
        }

        /** {@return how many releases the field keeps: more once a reference has been swapped into it (#1328)} */
        private int kept() {
            Swappers table = swappers;
            return table == null || table.ofPrimitives ? Release.KEPT : Release.KEPT_SWAPPED;
        }

        /** {@return the field's last release, {@code null} before the first} */
        @Nullable Release latest() {
            return latest;
        }

        /** {@return everything the field's writes published, {@code null} before the first} */
        @Nullable Stamp published() {
            Release release = latest;
            return release == null ? null : release.stamp;
        }

        /**
         * {@return what the write that stored {@code value} published, or the object
         * {@code read} when {@code byReference}; {@code null} for none}
         */
        @Nullable Stamp publishedBy(long value, @Nullable Object read, boolean byReference) {
            Release release = latest;
            return release == null ? null : release.publishedBy(value, read, byReference, kept());
        }

        /** {@return whether this is the clock of {@code object}'s field {@code name}} */
        boolean is(Object object, String name) {
            return belongsTo(object) && sameField(field, name);
        }

        /** {@return whether this clock is of a field of {@code object}, compared by identity} */
        @SuppressWarnings("ReferenceEquality") // identity is the point
        boolean belongsTo(Object object) {
            return owner.key.get() == object; // NOPMD CompareObjectsWithEquals - identity is the point
        }
    }

    /**
     * The releases of one guarded field that have left its window, by stored object, which is
     * held weakly (#1753): for each object the last release per owner, since a pool may put one
     * object into several containers under the same lock (HttpClient 4 puts an entry back into
     * its route's list and then the pool's), and a take matches the container it reads.
     * Bounded at {@value #MAX} objects and {@value #OWNERS} owners per object: past that a take
     * may find nothing, as before.
     */
    private static final class AgedReleases {

        /** The most objects one field keeps releases for. */
        static final int MAX = 4096;

        /** The most owners kept per object; the oldest goes first. */
        static final int OWNERS = 4;

        /** Keyed by {@link IdentityKey.Weak}, looked up with a strong key (#807). */
        private final Map<Object, Release[]> byObject = new ConcurrentHashMap<>();

        /** Where the keys arrive once their object is collected. */
        private final ReferenceQueue<Object> gone = new ReferenceQueue<>();

        void put(Object stored, Release release) {
            for (Reference<?> key = gone.poll(); key != null; key = gone.poll()) {
                byObject.remove(key);
            }
            Object key = IdentityKey.lookup(stored);
            Release[] present = byObject.get(key);
            // A put racing another for the same object may lose: a missed hand-off, never a
            // wrong one.
            if (present != null) {
                byObject.replace(key, present, with(present, release));
            } else if (byObject.size() < MAX) {
                byObject.putIfAbsent(new IdentityKey.Weak(stored, gone), new Release[] {release});
            }
        }

        /** {@return {@code present} with {@code release} first, replacing the same owner's} */
        private static Release[] with(Release[] present, Release release) {
            Release[] next = new Release[Math.min(present.length + 1, OWNERS)];
            next[0] = release;
            int n = 1;
            for (Release kept : present) {
                if (n < next.length && kept.value != release.value) {
                    next[n] = kept;
                    n++;
                }
            }
            return n == next.length ? next : Arrays.copyOf(next, n);
        }

        /** {@return the kept release of {@code stored} as {@code value}, {@code null} for none} */
        @Nullable Release get(Object stored, long value) {
            Release[] releases = byObject.get(IdentityKey.lookup(stored));
            if (releases != null) {
                for (Release release : releases) {
                    if (release.value == value) {
                        return release;
                    }
                }
            }
            return null;
        }
    }

    /**
     * The releases that last left one swapped reference slot's window, a fixed ring of
     * {@value #SIZE} written in turn (#1331). A read whose value's release more than sixteen
     * completed swaps pushed out of the window before its lookup finds it here, up to
     * {@value #SIZE} swaps further. Allocated once per slot, the first time a release leaves its
     * window; adding one allocates nothing. It keeps that many releases, and their clocks, alive
     * beside the window's sixteen.
     */
    private static final class LeftWindow extends AtomicReferenceArray<Release> {

        private static final long serialVersionUID = 1L;

        /** Releases kept, a power of two. */
        static final int SIZE = 32;

        private final AtomicInteger written = new AtomicInteger();

        LeftWindow() {
            super(SIZE);
        }

        void add(Release release) {
            set(written.getAndIncrement() & (SIZE - 1), release);
        }

        /**
         * {@return what the newest kept release that stored the object {@code read}, as
         * {@code value}, published; {@code null} for none} Only a release that said what it stored
         * counts: one that did not would match every read.
         */
        @Nullable Stamp publishedBy(long value, Object read) {
            int newest = written.get();
            for (int i = 1; i <= SIZE; i++) {
                Release release = get((newest - i) & (SIZE - 1));
                if (release != null && release.known && release.reference
                        && release.matches(value, read, true)) {
                    return release.stamp;
                }
            }
            return null;
        }
    }

    /**
     * The threads trying to swap a value into one reference slot right now, each listed from
     * {@link HappensBefore#swapping} to {@link HappensBefore#swapEnded} (#1328). A fixed table, so
     * announcing allocates nothing; a thread that finds it full goes on to the next table, made
     * the first time more threads than one table holds swap the slot at once and kept after
     * (#1330). Past {@value #LINKS} tables a thread is not listed, and its reader keeps the answer
     * it had before.
     */
    private static final class Swappers extends AtomicReferenceArray<ThreadClock> {

        private static final long serialVersionUID = 1L;

        /** Entries per table, a power of two: more threads swapping one slot at once is rare. */
        static final int SIZE = 8;

        /** The most tables one slot chains, {@value #SIZE} threads each. */
        static final int LINKS = 32;

        private static final AtomicReferenceFieldUpdater<Swappers, Swappers> OVERFLOW =
                AtomicReferenceFieldUpdater.newUpdater(Swappers.class, Swappers.class, "overflow");

        /** The table after this one; {@code null} until a thread finds this one full. */
        private transient volatile @Nullable Swappers overflow;

        /** This table's place in its slot's chain, the first being 1. */
        private final int link;

        /** Whether the slot holds a number or a flag rather than a reference. */
        final boolean ofPrimitives;

        /** Spins before a waiting reader starts yielding. */
        static final int SPINS = 64;

        /** The longest a reader waits for swaps to end, one millisecond. */
        static final long WAIT_NANOS = 1_000_000L;

        Swappers(boolean ofPrimitives) {
            this(1, ofPrimitives);
        }

        private Swappers(int link, boolean ofPrimitives) {
            super(SIZE);
            this.link = link;
            this.ofPrimitives = ofPrimitives;
        }

        /**
         * {@return the table after this one, made when there is none yet; {@code null} past
         * {@value #LINKS}} A thread calls it only after finding this table full.
         */
        @Nullable Swappers next() {
            Swappers after = overflow;
            if (after != null || link >= LINKS) {
                return after;
            }
            Swappers created = new Swappers(link + 1, ofPrimitives);
            // Lost the race to make it: one chain per slot, the winner's.
            return OVERFLOW.compareAndSet(this, null, created) ? created : overflow;
        }
    }

    /**
     * One release of a volatile field: everything published up to and including the write of
     * {@code value}, linked to the releases before it, the latest {@value #KEPT} of them kept, or
     * {@value #KEPT_SWAPPED} for a reference slot that has been swapped (#1328).
     *
     * <p>More than one, because a release precedes its write: between a later writer's release
     * and its store, a read still returns the earlier value, and must take the earlier release.
     * With two kept, two later writers in that window at once left a read of the earlier value
     * nothing to take, which reported the read's later accesses as racing that write (#813).
     *
     * <p>The value is a primitive's bits or a reference's identity hash. A reference is also held
     * by this record, weakly, as the {@link WeakReference} it is, so a read is matched to the
     * object it returned and not to another object sharing its hash (#813), with no allocation
     * beyond the record a release makes anyway and without keeping alive anything the program
     * stored. A stored object that has been collected cannot be the object a read holds. Immutable
     * but for {@link #previous}, which is only ever cleared.
     */
    private static final class Release extends WeakReference<Object> {

        /** How many releases of a field a read looks back over, the latest included. */
        static final int KEPT = 4;

        /**
         * How many a reference slot that has been swapped keeps (#1328). A swap is released after
         * its store, so the releases a late reader has to look past are not pending writers, of
         * which there are few, but completed swaps, of which a busy slot makes many between a
         * read and the lookup that follows it. Measured on a six-thread lock-free stack with every
         * detector on: with 4 kept, 17 reads in 59,139 found their value's release gone (six
         * runs); with 8, 5 in 74,129 and with 16, none in 73,878 (eight runs each). A field
         * written that often
         * keeps 1,289 to 1,743 bytes at 16 where it keeps 426 to 576 at 4, which is why a field
         * nobody swaps stays at {@link #KEPT}.
         */
        static final int KEPT_SWAPPED = 16;

        /** Everything the field's releases published, up to and including this one. */
        final Stamp stamp;

        /** The value this release's write stores, when {@link #known}: bits, or an identity hash. */
        final long value;

        /** Whether the writer said what it stores; a release that did not matches every read. */
        final boolean known;

        /** Whether the value is an object, which this record then refers to weakly. */
        final boolean reference;

        /**
         * The release before this one; {@code null} for none, and cleared once
         * as many later releases follow it as the field keeps, so it keeps at most that many. A read
         * racing the clearing sees the link or {@code null}, and either is a release it may take
         * or none; nothing is written here otherwise.
         */
        @Nullable Release previous;

        Release(Stamp stamp, long value, boolean known, @Nullable Object stored, boolean reference,
                @Nullable Release previous) {
            super(reference ? stored : null);
            this.stamp = stamp;
            this.value = value;
            this.known = known;
            this.reference = reference;
            this.previous = previous;
        }

        /**
         * {@return the release that follows this one when a thread with clock {@code mine} writes
         * {@code nextValue}, the object {@code nextStored} when {@code nextReference}; this very
         * release when that changes nothing}
         */
        Release then(Stamp mine, long nextValue, boolean nextKnown, @Nullable Object nextStored,
                     boolean nextReference) {
            Stamp merged = stamp.join(mine, NO_OWNER);
            if (merged == stamp && nextValue == value && nextKnown == known // NOPMD CompareObjectsWithEquals - join returns its receiver when nothing changed
                    && nextReference == reference && (!reference || refersTo(nextStored))) {
                return this;
            }
            return new Release(merged, nextValue, nextKnown, nextStored, nextReference, this);
        }

        /**
         * Clears the link past the {@code kept}th release, counting this one as the first.
         *
         * @return the release the link led to, which the field no longer keeps; {@code null} when
         *         nothing was cut
         */
        @Nullable Release trim(int kept) {
            Release last = this;
            for (int i = 1; i < kept && last != null; i++) {
                last = last.previous;
            }
            if (last == null) {
                return null;
            }
            Release dropped = last.previous;
            last.previous = null;
            return dropped;
        }

        /**
         * {@return what the latest kept release that stored {@code read} published, or that
         * stored the object {@code readObject} when {@code byReference}; {@code null} for none}
         *
         * <p>The latest that matches, because a read returns the value last stored, and a later
         * release with the same value is the write the read saw unless that writer has not
         * stored yet (the #813 limit a value stored twice keeps).
         */
        @Nullable Stamp publishedBy(long read, @Nullable Object readObject, boolean byReference,
                                    int kept) {
            Release release = this;
            for (int i = 0; i < kept && release != null; i++) {
                if (release.matches(read, readObject, byReference)) {
                    return release.stamp;
                }
                release = release.previous;
            }
            return null;
        }

        /** {@return whether this release stored what the read returned; one without a value matches all} */
        private boolean matches(long read, @Nullable Object readObject, boolean byReference) {
            return !known
                    || (value == read && (!reference || !byReference || refersTo(readObject)));
        }
    }

    /**
     * Creates the calling thread's clock, taking up a clock forked to it if there is one, or
     * returns the clock the thread already had.
     *
     * <p>A thread can lose its thread-locals while it runs: from JDK 24 the common pool's workers
     * are innocuous, and clear them every time they go idle and wake up again, often partway
     * through one parallel stream. A fresh clock would start that thread's count over, so it would
     * stop covering the thread's own accesses before the reset. It would also forget everything
     * the thread had acquired. It is still the same thread, so it keeps the clock it had.
     */
    private static ThreadClock start() {
        Thread me = Thread.currentThread();
        ThreadClock had = THREADS.get(me);
        if (had != null) {
            return had;
        }
        long id = me.threadId();
        Stamp stamp = Stamp.of(id);
        Stamp forked = FORKS.remove(me);
        if (forked != null) {
            stamp = stamp.join(forked, id);
        }
        ThreadClock clock = new ThreadClock(id, stamp);
        clock.launch = forked;
        THREADS.put(me, clock);
        for (Reference<?> gone = ENDED.poll(); gone != null; gone = ENDED.poll()) {
            RUNNING.remove(((ThreadRef) gone).id, gone);
        }
        RUNNING.put(id, new ThreadRef(me));
        return clock;
    }

    /**
     * {@return whether the thread with id {@code thread} has a clock and is still running}; a
     * thread that never had one is not in any clock but a test's synthetic one.
     */
    private static boolean running(long thread) {
        ThreadRef ref = RUNNING.get(thread);
        Thread running = ref == null ? null : ref.get();
        return running != null && running.isAlive();
    }

    /** A thread with a clock, by id, held weakly so that an ended thread can be collected. */
    private static final class ThreadRef extends WeakReference<Thread> {

        final long id;

        ThreadRef(Thread thread) {
            super(thread, ENDED);
            this.id = thread.threadId();
        }
    }

    /** One thread's clock. Only its own thread writes it; {@link #join} reads it from another. */
    private static final class ThreadClock implements OfThread {

        final long thread;

        /**
         * The field name {@link HappensBefore#existingFieldClock} last hashed, by identity, and its
         * {@link HappensBefore#simpleNameHash}. Read and written by the owning thread only.
         */
        @Nullable String hashedField;

        int hashedFieldHash;

        /** The stamp accesses get; replaced, never mutated. */
        volatile Stamp current;

        @Override
        public Stamp stamp() {
            if (published) {
                current = current.tick(thread);
                published = false;
                // An access after the release: the release can no longer be withdrawn.
                forgetRelease();
            }
            return current;
        }

        /**
         * What the thread that launched this thread's current work had done by then: the fork of its
         * thread, or the submission of the task it runs; {@code null} when unknown (#2262). Read and
         * written by the owning thread only.
         */
        @Nullable Stamp launch;

        /**
         * Whether {@link #current} has been handed to a synchronization object or a child since the
         * last tick. Read and written by the owning thread only.
         */
        boolean published;

        /**
         * The synchronization clock this thread's last {@link #release} changed, while
         * {@link #retract} can still withdraw it, with the value it replaced and the value it
         * installed. Read and written by the owning thread only.
         */
        @Nullable Clock lastRelease;

        @Nullable Stamp beforeLastRelease;

        @Nullable Stamp lastReleased;

        /**
         * The volatile field clock this thread's last {@link HappensBefore#releaseVolatile} changed
         * and the release it installed there, for {@link HappensBefore#withdrawVolatile} (#1316).
         * Read and written by the owning thread only.
         */
        @Nullable FieldClock lastVolatileClock;

        @Nullable Release lastVolatileRelease;

        /** This thread's last step of a counter, for {@link HappensBefore#countReached} (#2266). */
        final CounterKind.LastStep lastCount = new CounterKind.LastStep();

        /**
         * The volatile field clocks this thread used last, a lookup cache for
         * {@link HappensBefore#fieldClock}. Read and written by the owning thread only.
         */
        FieldClock @Nullable [] fieldClocks;

        /** Where the next clock goes in {@link #fieldClocks}. */
        int nextFieldClock;

        /**
         * The stamps {@link HappensBefore#acquireStamp} merged last, which merging again would not
         * change (#1973). Read and written by the owning thread only.
         */
        final @Nullable Stamp[] merged = new Stamp[4];

        /** Where the next stamp goes in {@link #merged}. */
        int nextMerged;

        /**
         * The object this thread is trying to swap into a slot, from {@link HappensBefore#swapping}
         * to {@link HappensBefore#swapEnded}, and {@code null} otherwise. Written by the owning
         * thread, read by a reader whose value no release stored (#1328).
         */
        volatile @Nullable Object swapping;

        /**
         * The stamp or mark it would store with it, 0 for a slot that has none, or the bits of a primitive.
         * Written before {@link #swapping}.
         */
        volatile long swappingBits;

        /** The slot's last release when the swap was announced. Written before {@link #swapping}. */
        volatile @Nullable Release swappingAfter;

        /** Whether the swap was announced as {@link HappensBefore#DOUBTFUL}. Written before {@link #swapping}. */
        volatile boolean swappingInDoubt;

        /** How many swaps this thread has announced, which tells one attempt from the next. Written first. */
        volatile int swaps;

        /** The table that lists this thread while it swaps. Read and written by the owning thread only. */
        @Nullable Swappers swappingInto;

        /** Where this thread is in {@link #swappingInto}. */
        int swapperSlot;

        ThreadClock(long thread, Stamp current) {
            this.thread = thread;
            this.current = current;
        }

        @SuppressWarnings("ReferenceEquality") // the very object swapped
        boolean isSwapping(int attempt, Object value, long bits) {
            return swapping == value && swappingBits == bits && swaps == attempt; // NOPMD CompareObjectsWithEquals - identity is the point
        }

        void forgetRelease() {
            lastRelease = null;
            beforeLastRelease = null;
            lastReleased = null;
        }
    }

    /**
     * An immutable vector clock: for each thread, how far into its history the holder is ordered.
     *
     * <p>Public only so the telemetry path can carry one from the accessing thread to the drain;
     * nothing outside the library constructs or reads one.
     */
    @API(status = Status.INTERNAL)
    public static final class Stamp {

        /** Marks an entry {@link #drop} dropped; every count kept is at least 1. */
        private static final int DROPPED = -1;

        /** Thread ids, ascending. Never mutated once the stamp exists. */
        private final long[] threads;

        /** The count known for the thread at the same index, except at {@link #own}. */
        private final int[] counts;

        /**
         * The one thread whose count is {@link #ownCount} rather than its slot in {@link #counts},
         * {@code NO_OWNER} for none. Always one of {@link #threads}. It is what lets a tick share
         * both arrays and allocate one object, whatever the clock's size (#840).
         */
        private final long own;

        private final int ownCount;

        private Stamp(long[] threads, int[] counts) {
            this(threads, counts, NO_OWNER, 0);
        }

        private Stamp(long[] threads, int[] counts, long own, int ownCount) {
            this.threads = threads;
            this.counts = counts;
            this.own = own;
            this.ownCount = ownCount;
        }

        /** {@return the count for the thread at {@code index}} */
        private int countAt(int index) {
            return threads[index] == own ? ownCount : counts[index];
        }

        /** {@return the clock a thread starts with: its own first entry and nothing else} */
        static Stamp of(long thread) {
            return new Stamp(new long[] {thread}, new int[] {1});
        }

        /** {@return how much of {@code thread}'s history this stamp is ordered after, 0 for none} */
        int countOf(long thread) {
            if (thread == own) {
                return ownCount;
            }
            int at = Arrays.binarySearch(threads, thread);
            return at < 0 ? 0 : counts[at];
        }

        /** {@return this stamp with {@code thread}'s own entry advanced by one} */
        Stamp tick(long thread) {
            if (thread == own) {
                return new Stamp(threads, counts, own, ownCount + 1);
            }
            int at = Arrays.binarySearch(threads, thread);
            if (at < 0) {
                return join(of(thread), thread);
            }
            if (own == NO_OWNER) {
                return new Stamp(threads, counts, thread, counts[at] + 1);
            }
            // Another thread's count rides beside the arrays; fold it in before this one does.
            int[] next = counts.clone();
            next[Arrays.binarySearch(threads, own)] = ownCount;
            next[at]++;
            return new Stamp(threads, next);
        }

        /**
         * {@return whether this stamp already knows everything {@code other} knows}
         *
         * <p>Both thread arrays are ascending, so one walk over the two answers it in
         * {@code O(n + m)}. A binary search per entry of {@code other} made this and
         * {@link #countOf} the two hottest frames of the agent's drain on library-heavy probes
         * (#1643).
         */
        boolean covers(Stamp other) {
            long[] mine = threads;
            long[] theirs = other.threads;
            boolean anyRetired = retiredCount > 0;
            if (theirs.length > mine.length && !anyRetired) {
                // Some thread of other's is missing here, and every count kept is at least 1.
                return false;
            }
            int at = 0;
            for (int i = 0; i < theirs.length; i++) {
                long thread = theirs[i];
                while (at < mine.length && mine[at] < thread) {
                    at++;
                }
                if (at == mine.length || mine[at] != thread || countAt(at) < other.countAt(i)) {
                    // A retired worker's entry is one a new stamp leaves out (#1857), so there is
                    // nothing to learn from it: without this, every read of a field an earlier
                    // round released built a fresh copy of the reader's clock.
                    if (anyRetired && retired(thread, NO_OWNER)) {
                        continue;
                    }
                    return false;
                }
            }
            return true;
        }

        /**
         * {@return the pointwise maximum of this stamp and {@code other}}
         *
         * <p>Returns this stamp itself when it already covers {@code other}, which is what keeps a
         * repeated acquire of the same clock allocation-free. Past {@link #MAX_ENTRIES} threads
         * the entries of threads that have ended are dropped first, then the lowest ids, never
         * {@code keep}'s (#1172). A retired worker's entry is left out whatever the size (#1857).
         *
         * @param other the clock to merge in
         * @param keep  the thread whose entry must survive the cap, {@code Long.MIN_VALUE} for none
         */
        Stamp join(Stamp other, long keep) {
            if (other == this || covers(other)) { // NOPMD CompareObjectsWithEquals - identity shortcut
                return this;
            }
            if (other.covers(this)) {
                return other;
            }
            long[] mergedThreads = new long[threads.length + other.threads.length];
            int[] mergedCounts = new int[mergedThreads.length];
            boolean anyRetired = retiredCount > 0;
            int size = 0;
            int left = 0;
            int right = 0;
            while (left < threads.length || right < other.threads.length) {
                long next;
                int count;
                if (right >= other.threads.length
                        || (left < threads.length && threads[left] < other.threads[right])) {
                    next = threads[left];
                    count = countAt(left);
                    left++;
                } else if (left >= threads.length || other.threads[right] < threads[left]) {
                    next = other.threads[right];
                    count = other.countAt(right);
                    right++;
                } else {
                    next = threads[left];
                    count = Math.max(countAt(left), other.countAt(right));
                    left++;
                    right++;
                }
                if (anyRetired && retired(next, keep)) {
                    continue; // a worker of a finished round, which no new stamp needs (#1857)
                }
                mergedThreads[size] = next;
                mergedCounts[size] = count;
                size++;
            }
            int excess = size - MAX_ENTRIES;
            if (excess <= 0) {
                return new Stamp(Arrays.copyOf(mergedThreads, size), Arrays.copyOf(mergedCounts, size));
            }
            // Past the cap, threads that have ended go first, then the lowest ids. A pool thread
            // is started early and keeps working, so its id is lower than every worker a long run
            // started since; dropped by id alone, a combine on one pool thread forgot the pool
            // thread that filled what it merges (#1172). A dropped entry is marked with count -1,
            // which no kept entry has.
            excess = drop(mergedThreads, mergedCounts, size, keep, excess, true);
            drop(mergedThreads, mergedCounts, size, keep, excess, false);
            long[] resultThreads = new long[MAX_ENTRIES];
            int[] resultCounts = new int[MAX_ENTRIES];
            int out = 0;
            for (int i = 0; i < size; i++) {
                if (mergedCounts[i] != DROPPED) {
                    resultThreads[out] = mergedThreads[i];
                    resultCounts[out] = mergedCounts[i];
                    out++;
                }
            }
            return new Stamp(resultThreads, resultCounts);
        }

        /**
         * Marks up to {@code excess} entries dropped, lowest ids first, never {@code keep}'s, and
         * with {@code endedOnly} only those of threads that are no longer running.
         *
         * @return how many entries are still to drop
         */
        private static int drop(long[] threads, int[] counts, int size, long keep, int excess,
                                boolean endedOnly) {
            int left = excess;
            for (int i = 0; i < size && left > 0; i++) {
                if (counts[i] != DROPPED && threads[i] != keep && (!endedOnly || !running(threads[i]))) {
                    counts[i] = DROPPED;
                    left--;
                }
            }
            return left;
        }

        /** {@return the number of threads this stamp knows about} */
        int size() {
            return threads.length;
        }

        @Override
        public String toString() {
            StringBuilder text = new StringBuilder("[");
            for (int i = 0; i < threads.length; i++) {
                if (i > 0) {
                    text.append(", ");
                }
                text.append(threads[i]).append(':').append(countAt(i));
            }
            return text.append(']').toString();
        }
    }
}
