package se.deversity.asynctest.diagnostics;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.AgentPoolHooks;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Lock awareness, shared by the detectors that watch a non-thread-safe instance.
 *
 * <p>Most of the {@code Shared*} family reduces its input to "how many distinct threads
 * touched this instance". A correctly guarded twin - the same code with every access inside
 * {@code synchronized (instance)} - records an identical event stream, so those detectors
 * reported the fix as loudly as the bug. {@code SharedTypeAccuracyEvalTest} measured that
 * directly: 19 of 19 fired on unguarded sharing, and 17 of 19 also fired on the guarded twin.
 *
 * <p>What closes that gap is the Eraser lockset, in {@code TrackedInstance}: per instance, the
 * intersection of the locks held at every recorded access. Non-empty means some lock protects
 * the instance consistently; empty means none does. The instance's own monitor is one member of
 * that set rather than a special case, so {@code synchronized (theInstance)} needs no
 * declaration, and {@link Thread#holdsLock(Object)} stays the cheap intrinsic that answers for
 * it - it takes no monitor, so asking cannot serialize the threads being observed.
 *
 * <h2>What it does not see</h2>
 *
 * <p>A lock the test never declared and the agent never saw. Without the agent, {@code
 * synchronized} on any object other than the tracked instance emits no callback the library can
 * observe, so such a lock enters the set only through {@link HeldLocks}; with it, woven monitor
 * instructions and woven {@code Lock} call sites feed that same set on their own. A lock acquired
 * only inside unwoven code stays invisible and the finding stands, which is the safe direction to
 * be wrong in; the detector wording says so, so such a finding stays a prompt to verify
 * synchronization rather than a verdict.
 *
 * <p>The probe reflects the thread that calls the record method. Detectors whose recording API
 * takes an explicit {@code Thread} parameter for attribution still probe the caller, which is
 * the thread actually inside (or outside) the guarded region.
 *
 * <h2>Sharing is judged within one round</h2>
 *
 * <p>The runner orders invocation rounds: every worker of one round has finished before the
 * next round's are submitted. Two threads that touched an instance in different rounds never
 * overlapped, and a lock that guarded every access of one round says nothing about the next. So
 * the verdict is taken per round: more than one thread, and no lock common to all of their
 * accesses, inside one round. Counting threads across the run reported an instance that one
 * thread per round used in turn; with virtual threads, where every body execution runs on a fresh
 * thread, that was any instance used in two rounds at all. The round comes from the
 * {@link Scope} the running context binds to its workers. A detector used with no context
 * installed sees one round, the whole run, which is what it saw before.
 *
 * <p>A round in which every access only read is not sharing either, however many threads made
 * the reads and whatever locks they held: reads race only with a write (#787). The write has to
 * be in the same window as the reads, so unguarded readers in one round and a writer in another,
 * which never overlapped them, are no finding. A detector that cannot tell a read from a write
 * records every access as a write, which keeps the verdict it had. Some reads write: a
 * {@code get} on an access-ordered {@link java.util.LinkedHashMap} relinks the entry, and one on a
 * {@link java.util.Calendar} after a {@code set} recomputes its fields. Those count as writes for
 * this rule ({@code TrackedInstance.readWrites}). A read the detector knows writes is recorded as a
 * write, so it needs an exclusive lock as well (#807): a {@code get} on a map known to be
 * access-ordered ({@link #relinksOnGet(Object)}), and a {@code Calendar} get after a recorded
 * {@code set}. A map's order is known where {@code java.util} is open to the library, or where the
 * agent saw the map built ({@link #linkedHashMapBuilt(Object, boolean)}). Where
 * it is not known, the lockset judges the read as a read, so a read lock held over it guards it. A
 * {@link java.util.WeakHashMap} read expunges cleared entries, but the JDK serializes that among
 * readers, so it is a read (see {@code readWrites}).
 *
 * <p>Within a round the verdict is also per owner. A pool that hands an instance out through a
 * queue gives it to one thread at a time, and a take is the edge between one owner's accesses
 * and the next's; {@link Scope#ownershipTaken(Object)} records it, from the agent's woven queue
 * takes and slot swaps or from {@code AsyncTestContext.ownershipTaken} by hand.
 *
 * <p>And within a window the verdict follows the {@link HappensBefore} model. Two threads whose
 * accesses the program orders never overlapped, however the scheduler ran them: one used the
 * instance and counted a latch down and the other used it once its {@code await} returned, or a
 * parent used it, started a child that used it and joined the child. Each access carries its
 * thread's clock, and a thread whose access is ordered after the window's latest one takes the
 * instance over instead of sharing it. An access the model does not order, because nothing
 * ordered it or because the edge was made in unwoven code and never declared, shares the
 * instance exactly as before: an edge only ever removes a finding, so two threads using the
 * instance at once still report.
 *
 * <p>A take-over also starts the lockset again. Nothing before it can overlap anything ordered
 * after it, so one thread setting an instance up unlocked and handing it to threads that then
 * always lock it is consistent locking (#746). That holds only while every later access is
 * ordered after the hand-off: one that is not may overlap the accesses before it, and from then
 * on the lockset starts at the latest earlier hand-off that access is ordered after, or at the
 * start of the window when there is none (#792). The owner hands the instance to itself the same
 * way: a thread ordered after the owner's accesses at an earlier clock, though not after its
 * latest, cannot overlap those, so a fill under one lock before a publication is not held against
 * the lock every later access takes (#1966). The same lockset answers
 * {@link TrackedInstance#sawUnguardedRound()}, so one lock before a hand-off and another after
 * it lose no update either: nothing after the hand-off can land between a read and a write
 * before it.
 *
 * <p>An access recorded for a thread other than the caller carries no clock. The caller's says
 * nothing about that thread, and the thread's own, read at the record, may already know an edge
 * made after the access, which would order the access after something it raced with. So such an
 * access never takes an instance over, and one after a hand-off is ordered after none of them.
 *
 * <p>Public only so that {@code AsyncTestContext} can own and bind the {@link Scope}, and so that
 * the agent's construction hook can report a map's order; everything else here is package-private
 * and belongs to the detectors.
 *
 * @since 1.12.3
 */
@API(status = Status.INTERNAL, since = "1.12.3")
public final class SelfGuard {

    /**
     * The wording every lock-aware detector appends to a finding, so the report says exactly
     * which synchronization the detector can and cannot see.
     */
    static final String REPORT_NOTE =
            " (accesses under the instance's own monitor count as guarded, as do accesses under a"
            + " lock declared with AsyncTestContext.holdingLock(...); a lock that was never"
            + " declared is not observed - verify external synchronization or use a per-thread"
            + " instance; a pool checkout the agent did not weave can be declared with"
            + " AsyncTestContext.ownershipTaken(...), and any other hand-off with"
            + " HappensBefore.release(...) and acquire(...))";

    private SelfGuard() {
    }

    /**
     * {@return whether a {@code get} on {@code map} is known to write it: {@code map} is a
     * {@link java.util.LinkedHashMap} in access order, the usual LRU cache, which relinks the entry
     * it returns (#807)}
     *
     * <p>The order is a package-private field of {@code java.util}, read when that package was open
     * to this library as this class first asked, by {@code --add-opens java.base/java.util=ALL-UNNAMED}
     * or an agent with {@code collections=true} attached before it, and otherwise from the first
     * {@link LinkedHashMapOrder#ofOpened} after the agent opened it (#2103); the library itself never
     * opens it. Otherwise the agent supplies it for a map built in a woven class by the three-argument
     * constructor, the only one that can set access order. Otherwise the order is unknown and this
     * is {@code false}, so a read lock held over the {@code get} still guards it, as it did before the
     * order could be read.
     *
     * @param map the map a {@code get} or {@code getOrDefault} reads
     */
    static boolean relinksOnGet(@Nullable Object map) {
        return LinkedHashMapOrder.of(map) == LinkedHashMapOrder.ACCESS;
    }

    /**
     * Records the order a woven {@code new LinkedHashMap(int, float, boolean)}, or a subclass's
     * call to that superclass constructor, gave {@code map} (#807).
     *
     * <p>The agent's construction hook is the caller. Held weakly: a map the code under test drops
     * is not kept alive for having been seen.
     *
     * @param map         the {@code LinkedHashMap} just built; {@code null} is ignored
     * @param accessOrder the constructor's third argument: {@code true} for access order, in which
     *                    a {@code get} relinks the entry it returns
     */
    public static void linkedHashMapBuilt(@Nullable Object map, boolean accessOrder) {
        if (map != null) {
            LinkedHashMapOrder.record(map, accessOrder);
        }
    }

    /**
     * Reads a {@link java.util.LinkedHashMap}'s order, where {@code java.util} lets it be read or
     * the agent saw the map built.
     */
    static final class LinkedHashMapOrder {

        /** The order could not be read, or the object is no {@code LinkedHashMap}. */
        static final int UNKNOWN = 0;

        /** A {@code get} moves the entry to the end: the map writes on every read of a key. */
        static final int ACCESS = 1;

        /** A {@code get} only reads. */
        static final int INSERTION = 2;

        /**
         * The package-private {@code accessOrder} field, or {@code null} on a JDK without it. It is
         * made accessible when this class initialises with {@code java.util} open, or else by the
         * first {@link #ofOpened} after the agent opened it, since the agent may attach after this
         * class was first asked (#2103 review).
         */
        private static final @Nullable Field ACCESS_ORDER = accessOrderField();

        /**
         * Whether {@link #ACCESS_ORDER} has been made accessible; once true it stays true. Asked once
         * here, for a JVM started with {@code java.util} open, then again only by {@link #ofOpened}.
         */
        private static volatile boolean accessOrderReadable = ACCESS_ORDER != null && readable(ACCESS_ORDER);

        /**
         * The order of each map the agent saw built, by identity; {@code true} for access order.
         * Keyed by {@link IdentityKey.Weak}, and looked up with the calling thread's
         * {@link IdentityKey#lookup} key, which equals it and which a detector's record path has
         * just made for the same map, so a lookup allocates nothing. Typed by {@code Object} for
         * that reason: the two key classes are equal to each other, not one class.
         */
        private static final Map<Object, Boolean> BUILT = new ConcurrentHashMap<>();

        /** Where the keys of {@link #BUILT} go once their map is collected. */
        private static final java.lang.ref.ReferenceQueue<Object> COLLECTED =
                new java.lang.ref.ReferenceQueue<>();

        private LinkedHashMapOrder() {
        }

        /**
         * {@return {@link #ACCESS}, {@link #INSERTION} or {@link #UNKNOWN} for {@code map}}
         *
         * @param map the object whose order is asked for
         */
        static int of(@Nullable Object map) {
            return of(map, false);
        }

        /**
         * {@return the order of {@code map}, as {@link #of}, first asking again whether the field
         * can be read} For a path only the agent reaches after opening {@code java.util}; record
         * paths call {@link #of}, which never pays for the access check while the package is closed.
         *
         * @param map the object whose order is asked for
         */
        static int ofOpened(@Nullable Object map) {
            return of(map, true);
        }

        private static int of(@Nullable Object map, boolean retryAccess) {
            if (!(map instanceof java.util.LinkedHashMap)) {
                return UNKNOWN;
            }
            Field field = ACCESS_ORDER;
            if (field != null && (accessOrderReadable || (retryAccess && readable(field)))) {
                try {
                    return field.getBoolean(map) ? ACCESS : INSERTION;
                } catch (IllegalAccessException e) { // NOPMD - unreadable here, the agent may know it
                    // fall through to what the agent saw
                }
            }
            if (BUILT.isEmpty()) {
                return UNKNOWN;
            }
            Boolean accessOrder = BUILT.get(IdentityKey.lookup(map));
            return accessOrder == null ? UNKNOWN : accessOrder ? ACCESS : INSERTION;
        }

        /**
         * Records the order the agent saw a map built with, first dropping the entries of maps
         * that have been collected.
         *
         * @param map         the map just built
         * @param accessOrder whether it is in access order
         */
        static void record(Object map, boolean accessOrder) {
            for (java.lang.ref.Reference<?> gone = COLLECTED.poll(); gone != null;
                    gone = COLLECTED.poll()) {
                BUILT.remove(gone);
            }
            BUILT.put(new IdentityKey.Weak(map, COLLECTED), accessOrder);
        }

        /**
         * {@return whether {@code field} can be read now} trySetAccessible answers false, and opens
         * nothing, until {@code java.util} is open to this library's module; it is asked again until
         * it answers true.
         */
        private static boolean readable(Field field) {
            if (accessOrderReadable) {
                return true;
            }
            boolean now;
            try {
                now = field.trySetAccessible();
            } catch (RuntimeException e) { // NOPMD - a security manager's refusal reads as closed
                now = false;
            }
            if (now) {
                accessOrderReadable = true;
            }
            return now;
        }

        private static @Nullable Field accessOrderField() {
            try {
                Field field = java.util.LinkedHashMap.class.getDeclaredField("accessOrder");
                return field.getType() == boolean.class ? field : null;
            } catch (NoSuchFieldException | RuntimeException e) { // NOPMD - unreadable is unknown
                return null;
            }
        }
    }

    /**
     * {@return whether the calling thread holds {@code instance}'s own monitor}
     *
     * @param instance the shared instance being accessed; {@code null} counts as unguarded
     */
    static boolean heldOn(@Nullable Object instance) {
        return instance != null && Thread.holdsLock(instance);
    }

    /** The calling thread's id, boxed once per thread for {@link #addThreadId} and {@link #callingThreadId}. */
    private static final ThreadLocal<Long> BOXED_THREAD_ID =
            ThreadLocal.withInitial(() -> Thread.currentThread().threadId());

    /** {@return the calling thread's id, boxed once per thread, to look it up in a map without allocating} */
    public static Long callingThreadId() {
        return BOXED_THREAD_ID.get();
    }

    /**
     * Adds {@code threadId} to {@code threadIds} without boxing it on every call.
     *
     * <p>For the thread-id sets on a record path, where nearly every call is a thread already
     * recorded. A bare {@code add} boxes on every call, 24 bytes once the id is past the
     * {@link Long} cache, which every worker's is (#812), and the compiler does not remove that
     * box. The calling thread's own id, the usual case, is boxed once per thread instead; an id
     * attributed to another thread is boxed as before. The membership test comes first because
     * it takes no lock, where an {@code add} of a present element may take the bin's monitor.
     *
     * @param threadIds a concurrent set of thread ids
     * @param threadId  the id to record
     * @return {@code true} when this call added the id, as {@link Set#add} answers
     */
    static boolean addThreadId(Set<Long> threadIds, long threadId) {
        Long boxed = threadId == Thread.currentThread().threadId()
                ? BOXED_THREAD_ID.get()
                : Long.valueOf(threadId);
        return !threadIds.contains(boxed) && threadIds.add(boxed);
    }

    /**
     * The round clock one run's sharing verdicts are taken against.
     *
     * <p>{@code AsyncTestContext} owns one per run. It binds it to each worker in {@code install}
     * and unbinds it in {@code uninstall}, so the binding falls under the same ThreadLocal symmetry
     * rule as the context itself, and advances it in {@code markInvocationStart}, which the runner
     * calls after the previous round's workers have all finished. Kept here rather than on the
     * context for the reason {@link WorkerSlot} is: a detector reads it, and diagnostics do not
     * reach up into the context.
     *
     * @since 1.12.3
     */
    @API(status = Status.INTERNAL, since = "1.12.3")
    public static final class Scope {

        private static final ThreadLocal<Scope> BOUND = new ThreadLocal<>();

        /** The scope a pool thread is lent for one handed task; see {@link #lend}. */
        private static final ThreadLocal<Scope> LENT = new ThreadLocal<>();

        /** The scope of each thread a run's thread started through a woven start, by thread id. */
        private static final Map<Long, WeakReference<Scope>> SPAWNED = new ConcurrentHashMap<>();

        /** Advanced by the runner thread between rounds, read by every recording worker. */
        private final AtomicInteger round = new AtomicInteger();

        /**
         * How many times each tracked instance has been taken, by identity. An entry exists only
         * for an instance some detector tracks, created on its first access, so a queue full of
         * untracked elements adds nothing here.
         *
         * <p>Keyed weakly (#1595). A strong key kept every instance a detector had seen alive for
         * the whole run, so a body that makes objects and drops them, a parser's or a file
         * system's, ran the test JVM out of heap. A collected instance cannot be taken again, so
         * its entry is removed when {@link #collected} reports it.
         */
        private final Map<Object, AtomicInteger> handOffs = new ConcurrentHashMap<>();

        /** Where the keys of {@link #handOffs} are enqueued once their instance is collected. */
        private final java.lang.ref.ReferenceQueue<Object> collected = new java.lang.ref.ReferenceQueue<>();

        /** Creates a scope in its first round; the context creates one per run. */
        public Scope() {
            // Nothing to set up: the round starts at 0 and advances from markInvocationStart.
        }

        /**
         * Binds {@code scope} to the calling thread. Called from {@code AsyncTestContext.install}.
         *
         * @param scope the running context's scope
         */
        public static void bind(Scope scope) {
            BOUND.set(scope);
        }

        /**
         * Unbinds the calling thread's scope, and drops its cached lookup key, so the thread keeps
         * no instance of the run it leaves. Called from {@code AsyncTestContext.uninstall()}.
         */
        public static void unbind() {
            BOUND.remove();
            IdentityKey.forgetLookup();
        }

        /**
         * Gives {@code child}, about to be started by a thread of the run that owns {@code scope},
         * that scope too (#834). Called by the context with its own registration.
         *
         * @param child the thread about to start
         * @param scope the starting thread's run's scope
         */
        public static void spawned(Thread child, Scope scope) {
            SPAWNED.put(child.threadId(), new WeakReference<>(scope));
        }

        /**
         * Lends {@code scope} to the calling pool thread for one handed task, or ends the loan with
         * {@code null} (#834). The context pairs the two in a {@code finally}.
         *
         * @param scope the run's scope, {@code null} to end the loan
         */
        public static void lend(@Nullable Scope scope) {
            if (scope == null) {
                LENT.remove();
            } else {
                LENT.set(scope);
            }
        }

        /**
         * Forgets the threads started into {@code scope}'s run, once its analysis starts (#834).
         *
         * @param scope the run's scope
         */
        public static void forgetSpawned(Scope scope) {
            SPAWNED.values().removeIf(entry -> {
                Scope spawnedInto = entry.get();
                return spawnedInto == null || spawnedInto == scope; // NOPMD CompareObjectsWithEquals - one scope per run
            });
        }

        /**
         * {@return the calling thread's scope, or {@code null} outside a run}: a worker's bound
         * scope, else one lent for a handed task, else that of the run whose thread started this
         * one (#834), else, opted in, that of the run that takes threads no run owns while it is
         * alone (#2253)
         */
        static @Nullable Scope current() {
            Scope scope = BOUND.get();
            if (scope != null) {
                return scope;
            }
            scope = LENT.get();
            if (scope != null) {
                return scope;
            }
            if (!SPAWNED.isEmpty()) {
                WeakReference<Scope> spawnedInto = SPAWNED.get(callingThreadId());
                scope = spawnedInto == null ? null : spawnedInto.get();
                if (scope != null) {
                    return scope;
                }
            }
            Unowned unowned = UNOWNED;
            return unowned == null ? null : unowned.scopeFor(Thread.currentThread().threadId());
        }

        /**
         * The run a thread no run owns works for, opted in with
         * {@code -Dasynctest.attributeUnownedThreads=true} (#2096, #2253): its scope while
         * {@code alone} says no other run has been in progress, for any thread but the runner's own.
         */
        private record Unowned(Scope scope, java.util.function.BooleanSupplier alone, long runnerThreadId) {
            @Nullable Scope scopeFor(long threadId) {
                return threadId != runnerThreadId && alone.getAsBoolean() ? scope : null;
            }
        }

        /** The run that takes threads no run owns, or {@code null}: at most one, the last to opt in. */
        private static volatile @Nullable Unowned UNOWNED;

        /**
         * Makes {@code scope} the one a thread no run owns reads while {@code alone} answers true,
         * except on the runner's thread (#2253); {@code alone == null} stops it, if {@code scope} is
         * still the one. Called by {@code AsyncTestContext.attributeUnownedThreads}.
         *
         * @param scope          the run's scope
         * @param alone          whether no other run has been in progress at any moment of this one, or {@code null} to stop
         * @param runnerThreadId the runner's thread, never attributed
         */
        public static void attributeUnowned(Scope scope, java.util.function.@Nullable BooleanSupplier alone, long runnerThreadId) {
            if (alone != null) {
                UNOWNED = new Unowned(scope, alone, runnerThreadId);
                return;
            }
            Unowned unowned = UNOWNED;
            if (unowned != null && unowned.scope == scope) { // NOPMD CompareObjectsWithEquals - one scope per run
                UNOWNED = null;
            }
        }

        /** Starts the next round. Called from {@code AsyncTestContext.markInvocationStart()}. */
        public void markInvocationStart() {
            round.incrementAndGet();
        }

        /** {@return the round in progress} */
        int round() {
            return round.get();
        }

        /**
         * Records that the calling thread has just taken sole ownership of {@code instance}.
         *
         * <p>A take out of a queue or a swap out of an atomic slot hands the object to one thread:
         * the structure held the only shared reference, so the previous owner put it back before
         * this one could take it. Accesses by different threads separated by a take are
         * therefore a hand-off, and the verdict counts threads per owner, within a round, rather
         * than across owners. An access still in flight from the previous owner after the take
         * joins the new owner's window and is reported, which is the use-after-return defect.
         *
         * <p>Called by the agent's woven takes and by {@code AsyncTestContext.ownershipTaken}.
         * A no-op on a thread outside a run (no scope bound, lent or spawned into, #1499), and for an
     * instance nothing tracks yet: before
         * its first recorded access there is nothing to separate it from. Allocates one
         * short-lived key per call only while this run tracks some instance.
         *
         * @param instance the instance the calling thread now owns; {@code null} is ignored
         */
        public static void ownershipTaken(@Nullable Object instance) {
            if (instance == null) {
                return;
            }
            // The scope the accesses are judged in, whichever way the thread has it: a pool thread
            // has the run's only as a loan, a spawned thread by its start (#1499).
            Scope scope = current();
            if (scope == null || scope.handOffs.isEmpty()) {
                return;
            }
            AtomicInteger taken = scope.handOffs.get(new IdentityKey(instance));
            if (taken != null) {
                taken.incrementAndGet();
            }
        }

        /** {@return the take counter for {@code instance}, registering it on first use} */
        AtomicInteger handOffsOf(Object instance) {
            for (java.lang.ref.Reference<?> gone = collected.poll(); gone != null; gone = collected.poll()) {
                handOffs.remove(gone);
            }
            AtomicInteger known = handOffs.get(IdentityKey.lookup(instance));
            if (known != null) {
                return known;
            }
            return handOffs.computeIfAbsent(new IdentityKey.Weak(instance, collected), ignored -> new AtomicInteger());
        }
    }

    /** One tracked instance's take counter, in the scope it was first accessed in. */
    private static final class Binding {

        final Scope scope;
        final AtomicInteger handOffs;

        Binding(Scope scope, AtomicInteger handOffs) {
            this.scope = scope;
            this.handOffs = handOffs;
        }
    }

    /**
     * What one round's accesses to an instance amount to.
     *
     * <p>Immutable and replaced by compare-and-set, so the record path takes no lock. An access
     * that changes nothing (the same thread again, with the same clock, under the same locks)
     * replaces nothing and allocates nothing; a new window costs one object per instance per
     * round, and so does an owner's access after a synchronization event changed its clock. A
     * take-over costs one more, the {@link HandOff} it keeps.
     */
    private static final class Window {

        /** The round and the ownership these accesses belong to; see {@code windowKey}. */
        final long key;

        /**
         * The thread that made this window's latest access in happens-before order: the first
         * thread seen, until an access by another thread that the {@link HappensBefore} model
         * orders after it hands the instance on. Every earlier access of an unshared window
         * happens before this owner's latest one.
         */
        final long owner;

        /** The owner's clock at its latest access, {@code null} when that access had none. */
        final HappensBefore.@Nullable Stamp ownerStamp;

        /** Whether an access no ordering explains, by another thread, was seen in this window. */
        final boolean shared;

        /**
         * The locks the verdict reads: held at every access since {@code handOff}, and at every
         * access in this window when there is none. Empty once one of those accesses held none of
         * them.
         */
        final int[] locks;

        /** The locks held at every access in this window, hand-offs or not. */
        final int[] windowLocks;

        /**
         * The ordered hand-off {@code locks} starts at, the latest one every access since is
         * ordered after, with the hand-offs before it; or {@code null} when {@code locks} covers
         * the whole window: before any hand-off, and once an access ordered after none of them
         * brought every earlier access back into the set.
         */
        final @Nullable HandOff handOff;

        /**
         * Whether one of the accesses {@code locks} covers was a write. Accesses that only read
         * cannot race one another however many threads make them, so a window is shared only
         * once one of them wrote (#787).
         */
        final boolean wrote;

        /** Whether any access in this window was a write, hand-offs or not. */
        final boolean windowWrote;

        /**
         * The thread that made this window's latest write, while the window is unshared; read only
         * when {@code writeStamp} is set.
         */
        final long writer;

        /**
         * The writer's clock at that write, {@code null} before the first write or when that write
         * had no clock. While the window is unshared, every write in it happens before this one,
         * so a read ordered after it is ordered after all of them (#1755).
         */
        final HappensBefore.@Nullable Stamp writeStamp;

        /**
         * The threads of a window shared by reads alone, each with its clock at its latest read,
         * so an access ordered after all of them can take the instance over (#1499); {@code null}
         * once the window wrote, before it is shared, or when a reader's clock is not known.
         */
        final @Nullable Readers readers;

        /**
         * The locks held at every access the owner made with its current clock, while the window
         * is unshared; what {@code locks} reads once {@code segments} is set aside (#1966).
         */
        final int[] ownLocks;

        /** Whether one of the accesses {@code ownLocks} covers was a write. */
        final boolean ownWrote;

        /**
         * The owner's earlier clocks since {@code handOff} or the start of the window, newest
         * first, while the window is unshared; {@code null} before the owner's clock first changed
         * and once the window is shared.
         */
        final @Nullable Segment segments;

        Window(long key, long owner, HappensBefore.@Nullable Stamp ownerStamp, boolean shared,
               int[] locks, int[] windowLocks, @Nullable HandOff handOff, boolean wrote,
               boolean windowWrote) {
            // A window starts at one access, so its latest write is that access or none, and its
            // owner has had one clock.
            this(key, owner, ownerStamp, shared, locks, windowLocks, handOff, wrote, windowWrote, null,
                    owner, windowWrote ? ownerStamp : null, locks, wrote, null);
        }

        @SuppressWarnings("PMD.ExcessiveParameterList") // one immutable value, built in one place
        Window(long key, long owner, HappensBefore.@Nullable Stamp ownerStamp, boolean shared,
               int[] locks, int[] windowLocks, @Nullable HandOff handOff, boolean wrote,
               boolean windowWrote, @Nullable Readers readers, long writer,
               HappensBefore.@Nullable Stamp writeStamp, int[] ownLocks, boolean ownWrote,
               @Nullable Segment segments) {
            this.key = key;
            this.owner = owner;
            this.ownerStamp = ownerStamp;
            this.shared = shared;
            this.locks = locks;
            this.windowLocks = windowLocks;
            this.handOff = handOff;
            this.wrote = wrote;
            this.windowWrote = windowWrote;
            this.readers = readers;
            this.writer = writer;
            this.writeStamp = writeStamp;
            this.ownLocks = ownLocks;
            this.ownWrote = ownWrote;
            this.segments = segments;
        }
    }

    /**
     * The accesses the owner of an unshared window made with one clock, with the ones before it
     * (#1966).
     *
     * <p>An owner that fills an instance under one lock, publishes it, and goes on using it under
     * another lock before a second thread arrives has one window with both locks in it, and the
     * second thread, ordered after the publication but not after the owner's latest access,
     * shared that window and emptied its lockset. Yet nothing it does can overlap the fill: it is
     * ordered after every access the owner made with the clock it published. So when a second
     * thread is ordered after one of these, the window is handed off there, as if the owner had
     * handed the instance to itself, and the verdict reads only the locks held since; the walk
     * back an unordered access already makes through the hand-offs then needs nothing new.
     *
     * <p>Immutable, allocated when the owner's clock changes, which a release makes. A segment
     * whose locks and writes equal the one before it is merged into it, which loses nothing:
     * falling back past either reads the same locks. Past {@link #MAX_KEPT} the newest two merge
     * whatever they hold, which can only add a finding.
     */
    private static final class Segment {

        /** How many of the owner's clocks one window keeps. Chosen as generous, not measured. */
        static final int MAX_KEPT = 8;

        /** The owner's clock at these accesses. */
        final HappensBefore.Stamp stamp;

        /** The locks held at every one of these accesses, and of any segment merged into them. */
        final int[] locks;

        /** Whether one of them was a write. */
        final boolean wrote;

        /** The segment before this one, {@code null} for the first kept. */
        final @Nullable Segment previous;

        /** How many segments this one and those before it keep. */
        final int depth;

        private Segment(HappensBefore.Stamp stamp, int[] locks, boolean wrote,
                        @Nullable Segment previous, int depth) {
            this.stamp = stamp;
            this.locks = locks;
            this.wrote = wrote;
            this.previous = previous;
            this.depth = depth;
        }

        /**
         * {@return the segments after the owner's accesses at {@code stamp}, holding {@code locks}
         * and writing when {@code wrote}, are closed onto {@code latest}}
         */
        static Segment close(@Nullable Segment latest, HappensBefore.Stamp stamp, int[] locks,
                             boolean wrote) {
            if (latest == null) {
                return new Segment(stamp, locks, wrote, null, 1);
            }
            if (latest.depth >= MAX_KEPT || (latest.wrote == wrote && Arrays.equals(latest.locks, locks))) {
                return new Segment(stamp, retain(latest.locks, locks), latest.wrote || wrote,
                        latest.previous, latest.depth);
            }
            return new Segment(stamp, locks, wrote, latest, latest.depth + 1);
        }
    }

    /**
     * The readers of a window that only read, each with its clock at its latest read (#1499).
     *
     * <p>Reads alone cannot race, so several threads reading at once share the window without a
     * finding; but shared, the window looked for no hand-off again, and a write ordered after every
     * one of those reads, as after a barrier, still joined it and was reported. An access the model
     * orders after each reader's latest read follows every access of the window, so it starts the
     * window again, as an ordered hand-off does. Immutable; at most {@link #MAX} readers are kept,
     * past which none are, and the window stays shared, which can only add a finding.
     */
    private static final class Readers {

        /** The most readers one window keeps. Chosen as generous for a read phase, not measured. */
        static final int MAX = 8;

        final long[] threads;
        final HappensBefore.Stamp[] stamps;

        private Readers(long[] threads, HappensBefore.Stamp[] stamps) {
            this.threads = threads;
            this.stamps = stamps;
        }

        /** {@return the readers of a window two reads have just shared, or {@code null} without both clocks} */
        static @Nullable Readers of(long first, HappensBefore.@Nullable Stamp firstStamp,
                                    long second, HappensBefore.@Nullable Stamp secondStamp) {
            if (firstStamp == null || secondStamp == null) {
                return null;
            }
            return new Readers(new long[] {first, second}, new HappensBefore.Stamp[] {firstStamp, secondStamp});
        }

        /**
         * {@return these readers with {@code thread}'s latest read at {@code stamp}: this object when
         * nothing changed, {@code null} when the clock is unknown or there are too many readers}
         */
        @SuppressWarnings("ReferenceEquality") // a clock is replaced, never mutated
        @Nullable Readers with(long thread, HappensBefore.@Nullable Stamp stamp) {
            if (stamp == null) {
                return null;
            }
            for (int i = 0; i < threads.length; i++) {
                if (threads[i] == thread) {
                    if (stamps[i] == stamp) { // NOPMD CompareObjectsWithEquals - a clock is replaced, never mutated
                        return this;
                    }
                    HappensBefore.Stamp[] next = stamps.clone();
                    next[i] = stamp;
                    return new Readers(threads, next);
                }
            }
            if (threads.length >= MAX) {
                return null;
            }
            long[] moreThreads = Arrays.copyOf(threads, threads.length + 1);
            HappensBefore.Stamp[] moreStamps = Arrays.copyOf(stamps, stamps.length + 1);
            moreThreads[threads.length] = thread;
            moreStamps[stamps.length] = stamp;
            return new Readers(moreThreads, moreStamps);
        }

        /** {@return whether an access by {@code thread} at {@code stamp} follows every other reader's latest read} */
        boolean allOrderedBefore(long thread, HappensBefore.@Nullable Stamp stamp) {
            if (stamp == null) {
                return false;
            }
            for (int i = 0; i < threads.length; i++) {
                if (threads[i] != thread && !HappensBefore.ordered(threads[i], stamps[i], thread, stamp)) {
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * An ordered hand-off inside a window, with the ones before it (#792).
     *
     * <p>An access ordered after an earlier hand-off but not after a later one may overlap the
     * accesses since the earlier one and none before it, so the verdict falls back to that one
     * rather than to the whole window. Immutable, like the window, and allocated only at a
     * take-over.
     *
     * <p>When a take-over finds {@link #MAX_KEPT} of them, the chain first drops every hand-off
     * but the first that a fallback gains nothing from: one where the locks and writes since it
     * are those since the hand-off before it, so an access ordered after it and one ordered only
     * after the one before are judged alike (#821). Such a hand-off stays redundant, because what
     * follows it only ever shrinks the locks and adds writes. Every hand-off kept then either
     * adds a lock to what a fallback reads or keeps a write out of it, and the locks are those
     * held at every access since the latest hand-off, so the chain stays at {@code MAX_KEPT} or
     * more only while the owner holds at least {@code MAX_KEPT - 2} locks at every access. Then
     * it grows by the new hand-off rather than merging two, which made an access ordered after
     * the merged one fall back one further (#830), and each take-over prunes it again. It never
     * outgrows the locks one access holds, at most {@code HeldLocks}' depth cap plus the
     * instance's own monitor, by more than three: the first, the one keeping a write out, and
     * the new one.
     */
    private static final class HandOff {

        /** How many hand-offs one window keeps before it drops those a fallback gains nothing from. */
        static final int MAX_KEPT = 8;

        /** The owner before this hand-off. */
        final long owner;

        /** That owner's clock at its last access before this hand-off. */
        final HappensBefore.Stamp stamp;

        /**
         * The locks held at every access from {@code previous} up to this hand-off, or from the
         * latest one dropped since as redundant, whose accesses before add nothing a fallback
         * reads; not read when there is no {@code previous}, since falling back past this one
         * reaches the whole window.
         */
        final int[] locksBefore;

        /** Whether one of the accesses {@code locksBefore} covers was a write. */
        final boolean wroteBefore;

        /** The hand-off before this one in the same window, {@code null} for the first kept. */
        final @Nullable HandOff previous;

        /** How many hand-offs this one and those before it keep. */
        final int depth;

        private HandOff(long owner, HappensBefore.Stamp stamp, int[] locksBefore,
                        boolean wroteBefore, @Nullable HandOff previous, int depth) {
            this.owner = owner;
            this.stamp = stamp;
            this.locksBefore = locksBefore;
            this.wroteBefore = wroteBefore;
            this.previous = previous;
            this.depth = depth;
        }

        /**
         * {@return the hand-off from {@code owner}, whose last access carried {@code stamp}, after
         * {@code latest}, where {@code locks} and {@code wrote} cover the accesses since
         * {@code latest}}
         */
        static HandOff after(@Nullable HandOff latest, long owner, HappensBefore.Stamp stamp,
                             int[] locks, boolean wrote) {
            if (latest == null) {
                return new HandOff(owner, stamp, locks, wrote, null, 1);
            }
            // Still MAX_KEPT or more once pruned: every one kept matters, so the chain grows rather
            // than absorbing one, and is pruned again at the next take-over (#830).
            HandOff kept = latest.depth < MAX_KEPT ? latest : withoutRedundant(latest, locks, wrote);
            return new HandOff(owner, stamp, locks, wrote, kept, kept.depth + 1);
        }

        /**
         * {@return the chain ending at {@code handOff} without the hand-offs, other than the
         * first, whose fallback reads what the one before it does, where {@code since} and
         * {@code wroteSince} cover the accesses after {@code handOff}}
         *
         * <p>A hand-off is redundant when every lock in {@code since} was also held before it,
         * back to the hand-off before, and it keeps no write out: falling back past it then
         * changes nothing. A walk reaching the hand-off before has already intersected what came
         * after, so a dropped hand-off's own locks and writes are not carried anywhere. Recurses
         * once per hand-off in the chain, {@link #MAX_KEPT} deep unless every one kept matters,
         * and allocates only the hand-offs after the earliest one dropped and a narrowed lock set
         * per hand-off kept.
         */
        @SuppressWarnings("ReferenceEquality") // a hand-off is replaced, never mutated
        private static HandOff withoutRedundant(HandOff handOff, int[] since, boolean wroteSince) {
            HandOff previous = handOff.previous;
            if (previous == null) {
                return handOff;
            }
            int[] before = retain(since, handOff.locksBefore);
            boolean wroteBefore = wroteSince || handOff.wroteBefore;
            HandOff keptBefore = withoutRedundant(previous, before, wroteBefore);
            if (before == since && wroteBefore == wroteSince) { // NOPMD CompareObjectsWithEquals - retain returns its input when nothing dropped
                return keptBefore;
            }
            if (keptBefore == previous) { // NOPMD CompareObjectsWithEquals - nothing before it was dropped
                return handOff;
            }
            return new HandOff(handOff.owner, handOff.stamp, handOff.locksBefore,
                    handOff.wroteBefore, keptBefore, keptBefore.depth + 1);
        }
    }

    /** {@return the members of {@code set} that {@code other} also has; {@code set} when all are} */
    private static int[] retain(int[] set, int[] other) {
        int kept = 0;
        for (int lock : set) {
            if (contains(other, lock)) {
                kept++;
            }
        }
        if (kept == set.length) {
            return set;
        }
        if (kept == 0) {
            return HeldLocks.NONE;
        }
        int[] survivors = new int[kept];
        int at = 0;
        for (int lock : set) {
            if (contains(other, lock)) {
                survivors[at] = lock;
                at++;
            }
        }
        return survivors;
    }

    private static boolean contains(int[] set, int lock) {
        for (int member : set) {
            if (member == lock) {
                return true;
            }
        }
        return false;
    }

    /**
     * Per-instance lock bookkeeping, extended by a detector's own state class.
     *
     * <p>Holds the Eraser candidate set: the locks that were held at <em>every</em> recorded
     * access to this instance, as an intersection that only ever shrinks. While it is non-empty
     * some lock consistently protects the instance and there is nothing to report. Once it is
     * empty no lock does, and the accesses were racing.
     *
     * <p>The instance's own monitor is one member of that set rather than a special case, so
     * {@code synchronized (theInstance)} keeps working with no declaration at all, and a
     * {@code ReentrantLock} or a private lock object works once the test declares it through
     * {@link HeldLocks}.
     */
    abstract static class TrackedInstance {

        /**
         * Locks common to every access so far. {@code null} until the first access; empty once
         * the intersection has collapsed, which is the reportable state.
         *
         * <p>An {@link java.util.concurrent.atomic.AtomicReference} rather than a monitor because
         * this runs on the record path of detectors whose whole job is observing contention:
         * taking a lock here could serialize the very threads being watched and hide the race.
         * The update is a CAS loop over a value that only shrinks, so it terminates.
         */
        private final AtomicReference<int[]> candidateLocks = new AtomicReference<>();

        /** The round in progress for this instance; {@code null} before its first access. */
        private final AtomicReference<@Nullable Window> window = new AtomicReference<>();

        /** Latched once one round saw two threads and no lock common to all their accesses. */
        private volatile boolean unguardedSharing;

        /** Latched once one round saw no lock common to all its accesses, however many threads. */
        private volatile boolean unguardedRound;

        /** This instance's take counter, bound on its first access inside a run. */
        private volatile @Nullable Binding binding;

        /**
         * Records one access to {@code instance}, intersecting the candidate set with the locks
         * the calling thread holds right now.
         *
         * <p>Call this from the record path, on the accessing thread, before any analysis
         * bookkeeping - the probe is only meaningful while the caller is still inside the region
         * it is being asked about.
         *
         * @param instance the shared instance being accessed
         */
        final void noteAccess(@Nullable Object instance) {
            noteAccess(instance, true);
        }

        /**
         * Records one access to {@code instance}, saying whether it is a write.
         *
         * <p>The distinction exists for locks held in shared mode: the read view of a
         * {@link java.util.concurrent.locks.ReentrantReadWriteLock} guards a read and nothing
         * else, so it stays in the set for a read and drops out for a write. A read also never
         * makes a window shared on its own: the window needs a write as well
         * ({@link #sawUnguardedSharing()}). A caller that does not know treats the access as a
         * write, which is the direction that can only add a finding.
         *
         * @param instance the shared instance being accessed
         * @param forWrite whether the access mutates the instance
         */
        final void noteAccess(@Nullable Object instance, boolean forWrite) {
            noteAccess(instance, forWrite, Thread.currentThread().threadId());
        }

        /**
         * Records one access to {@code instance}, attributed to the thread {@code threadId}.
         *
         * <p>For the detectors whose recording API names the accessing thread: the round verdict
         * counts that thread, while the lock probe still asks the caller, as everywhere here.
         *
         * @param instance the shared instance being accessed
         * @param forWrite whether the access mutates the instance
         * @param threadId the thread the access is attributed to
         */
        final void noteAccess(@Nullable Object instance, boolean forWrite, long threadId) {
            noteRunLockset(instance, forWrite);
            noteRound(instance, forWrite, forWrite || readWrites(instance), threadId);
            AgentPoolHooks.accessStamped(); // inside a pool's returnObject, still before the next borrow (#2208)
        }

        /**
         * {@return whether a read of {@code instance} may write it, so that it counts as a write
         * for the rule that a window whose accesses all read is not shared (#787)}
         *
         * <p>A {@code get} on an access-ordered {@link java.util.LinkedHashMap} moves the entry to
         * the end of the list, and a {@code get} on a {@link java.util.Calendar} after a
         * {@code set} recomputes the fields into the instance, so readers alone race one another.
         * A read of a {@link java.util.WeakHashMap} is not listed although it expunges cleared
         * entries: the JDK unlinks each one inside {@code synchronized (queue)}, keeps the
         * unlinked entry's {@code next} for a traversal standing on it, and never returns a
         * cleared entry's value, so readers alone do not race (#807). Whether a
         * {@code LinkedHashMap} is access-ordered is private to {@code java.util}, so every one
         * counts unless {@link LinkedHashMapOrder} knows it is insertion-ordered, from the field or
         * from the agent, which keeps the verdict one whose order is unknown had before #787.
         * Only the round rule reads this: the lockset still judges the access as a read, so a read
         * lock held over it guards it, unless the detector knew the read writes and recorded it as
         * a write (#807).
         *
         * @param instance the instance being read
         */
        static boolean readWrites(@Nullable Object instance) {
            return (instance instanceof java.util.LinkedHashMap
                            && LinkedHashMapOrder.of(instance) != LinkedHashMapOrder.INSERTION)
                    || instance instanceof java.util.Calendar;
        }

        private void noteRunLockset(@Nullable Object instance, boolean forWrite) {
            if (instance == null) {
                candidateLocks.set(HeldLocks.NONE);
                return;
            }
            int[] current = candidateLocks.get();
            // Fast path: already collapsed, and it can never grow again, so nothing to compute.
            if (current != null && current.length == 0) {
                return;
            }
            while (true) {
                // The compare-and-set is unconditional even when nothing dropped out: the write
                // is then the same reference back, which costs one uncontended CAS and saves
                // having to signal "unchanged" out of band.
                int[] next = HeldLocks.intersect(current, instance, forWrite);
                if (candidateLocks.compareAndSet(current, next)) {
                    return;
                }
                current = candidateLocks.get();
                if (current != null && current.length == 0) {
                    return;
                }
            }
        }

        private void noteRound(@Nullable Object instance, boolean forWrite, boolean writes,
                               long threadId) {
            // Once one round has raced, the verdict cannot change back, so nothing to compute.
            if (unguardedSharing) {
                return;
            }
            long key = windowKey(instance);
            // The caller's clock, and only for an access it makes itself: a clock says nothing
            // about the thread an access is attributed to on its behalf, so such an access carries
            // none and orders nothing. That thread's own clock is not a substitute: read now, it
            // may know an edge made after the access (#792). The snapshot changes only at a
            // synchronization event.
            HappensBefore.@Nullable Stamp stamp = threadId == Thread.currentThread().threadId()
                    ? HappensBefore.current()
                    : null;
            Window current = window.get();
            while (true) {
                Window next = advance(current, key, instance, forWrite, writes, threadId, stamp);
                if (next == current // NOPMD CompareObjectsWithEquals - unchanged window, nothing to publish
                        || window.compareAndSet(current, next)) {
                    if (next.locks.length == 0) {
                        if (!unguardedRound) {
                            unguardedRound = true;
                        }
                        if (next.shared && next.wrote) {
                            unguardedSharing = true;
                        }
                    }
                    return;
                }
                current = window.get();
            }
        }

        /**
         * {@return the window the calling thread's access belongs to: the round in the high half,
         * how many times the instance has been taken in the low half, so a later round or a later
         * owner always compares greater}
         */
        private long windowKey(@Nullable Object instance) {
            Scope scope = Scope.current();
            if (scope == null) {
                return 0L;
            }
            long round = (long) scope.round() << 32;
            if (instance == null) {
                return round;
            }
            Binding bound = binding;
            if (bound == null
                    || bound.scope != scope) { // NOPMD CompareObjectsWithEquals - one scope per run, by identity
                // Two threads may both get here on a first access; computeIfAbsent hands both the
                // same counter, so either binding is the right one.
                bound = new Binding(scope, scope.handOffsOf(instance));
                binding = bound;
            }
            return round | (bound.handOffs.get() & 0xFFFF_FFFFL);
        }

        @SuppressWarnings("ReferenceEquality") // intersect returns its input array when nothing dropped
        private static Window advance(@Nullable Window current, long key, @Nullable Object instance,
                                      boolean forWrite, boolean writes, long threadId,
                                      HappensBefore.@Nullable Stamp stamp) {
            if (current == null || key > current.key) {
                // The first access of a round: nothing recorded earlier in the run overlapped it.
                int[] locks = probe(null, instance, forWrite);
                return new Window(key, threadId, stamp, false, locks, locks, null, writes, writes);
            }
            // The same window, or an access still in flight from an older round or owner while a
            // newer one has started. The latter joins the newer window, the direction that can
            // only add a finding: it is an old owner still using what it handed on.
            Readers readers = current.readers;
            if (current.shared && !current.windowWrote && readers != null
                    && readers.allOrderedBefore(threadId, stamp)) {
                // Shared by reads alone, and every one of them is ordered before this access: it
                // overlaps none of them, nor does anything ordered after it, so the window starts
                // again here, as at an ordered hand-off (#1499).
                int[] locks = probe(null, instance, forWrite);
                return new Window(current.key, threadId, stamp, false, locks, locks, null, writes, writes);
            }
            boolean shared = current.shared;
            long owner = current.owner;
            HappensBefore.@Nullable Stamp ownerStamp = current.ownerStamp;
            boolean handedOff = false;
            boolean readAfterLastWrite = false;
            long writer = current.writer;
            HappensBefore.@Nullable Stamp writeStamp = current.writeStamp;
            int[] ownLocks = current.ownLocks;
            boolean ownWrote = current.ownWrote;
            Segment segments = current.segments;
            Segment orderedAfter = null;
            if (!shared) {
                if (threadId == owner) {
                    if (stamp != null && ownerStamp != null
                            && stamp != ownerStamp) { // NOPMD CompareObjectsWithEquals - a clock is replaced, never mutated
                        // The owner's clock moved on, at a release: a later thread may be ordered
                        // after the accesses it made with the old one, and those alone (#1966).
                        segments = Segment.close(segments, ownerStamp, ownLocks, ownWrote);
                        ownLocks = probe(null, instance, forWrite);
                        ownWrote = writes;
                    } else {
                        ownLocks = ownLocks.length == 0 ? ownLocks : probe(ownLocks, instance, forWrite);
                        ownWrote = ownWrote || writes;
                    }
                    ownerStamp = stamp;
                } else if (HappensBefore.ordered(owner, ownerStamp, threadId, stamp)) {
                    // Ordered after the owner's latest access, and so, by transitivity, after
                    // every access of this window: a hand-off, not an overlap.
                    handedOff = true;
                    owner = threadId;
                    ownerStamp = stamp;
                } else if (!writes && writeStamp != null
                        && HappensBefore.ordered(writer, writeStamp, threadId, stamp)) {
                    // A read ordered after the window's latest write, and so after every write in
                    // it, that overlaps only reads the owner made since: a value built, published
                    // through a ConcurrentHashMap and then read by the thread that built it as
                    // well as by those that got it from the map (#1755). Reads cannot race reads,
                    // so the writes are left behind at that write, as at a hand-off.
                    shared = true;
                    readAfterLastWrite = true;
                    readers = null;
                } else {
                    shared = true;
                    readers = current.windowWrote || writes
                            ? null
                            : Readers.of(owner, ownerStamp, threadId, stamp);
                    orderedAfter = latestOrderedBefore(segments, owner, threadId, stamp);
                }
            } else if (readers != null) {
                readers = current.windowWrote || writes ? null : readers.with(threadId, stamp);
            }
            int[] windowLocks = current.windowLocks.length == 0
                    ? current.windowLocks
                    : probe(current.windowLocks, instance, forWrite);
            boolean windowWrote = current.windowWrote || writes;
            HandOff handOff = current.handOff;
            int[] locks;
            boolean wrote;
            if (writes && !shared) {
                writer = threadId;
                writeStamp = stamp;
            }
            if (handedOff) {
                // Every earlier access of the window happens before this one, so none of them can
                // overlap it or anything ordered after it: the lockset starts again here (#746),
                // for as long as every later access is ordered after the previous owner's last.
                // So do the writes: one made before the hand-off cannot race a read after it. The
                // hand-off is kept with the ones before it, for an access ordered after one of
                // those but not after this one. The previous owner's clock is known here: the
                // model ordered this access after it.
                handOff = HandOff.after(current.handOff, current.owner,
                        Objects.requireNonNull(current.ownerStamp), current.locks,
                        current.wrote);
                locks = probe(null, instance, forWrite);
                wrote = writes;
                ownLocks = locks;
                ownWrote = writes;
                segments = null;
            } else if (orderedAfter != null) {
                // Ordered after the owner's accesses with an earlier clock, though not after its
                // latest: none of those, nor any before them, can overlap this access or anything
                // ordered after it, so the owner handed the instance on there, to itself (#1966).
                // The lockset and the writes are those of the owner's accesses since, and this
                // one's; an access ordered after none of the owner's clocks walks back past the
                // hand-off as it would past any other.
                int[] since = current.ownLocks.length == 0
                        ? current.ownLocks
                        : probe(current.ownLocks, instance, forWrite);
                boolean wroteSince = current.ownWrote || writes;
                // The newer segments: orderedAfter is one of them, so the walk ends before null.
                Segment later = Objects.requireNonNull(segments);
                while (later != orderedAfter) { // NOPMD CompareObjectsWithEquals - a segment is replaced, never mutated
                    since = retain(since, later.locks);
                    wroteSince = wroteSince || later.wrote;
                    later = Objects.requireNonNull(later.previous);
                }
                int[] before = orderedAfter.locks;
                boolean wroteBefore = orderedAfter.wrote;
                for (Segment earlier = orderedAfter.previous; earlier != null; earlier = earlier.previous) {
                    before = retain(before, earlier.locks);
                    wroteBefore = wroteBefore || earlier.wrote;
                }
                handOff = HandOff.after(current.handOff, current.owner, orderedAfter.stamp, before,
                        wroteBefore);
                locks = since;
                wrote = wroteSince;
            } else if (readAfterLastWrite) {
                // The lockset goes on from the previous hand-off rather than starting again, since
                // it must still cover the owner's reads since the write: a later write has to
                // share a lock with those too.
                handOff = HandOff.after(current.handOff, writer, Objects.requireNonNull(writeStamp),
                        current.locks, current.wrote);
                locks = current.locks.length == 0
                        ? current.locks
                        : probe(current.locks, instance, forWrite);
                wrote = false;
            } else if (handOff == null) {
                locks = windowLocks;
                wrote = windowWrote;
            } else {
                locks = current.locks.length == 0
                        ? current.locks
                        : probe(current.locks, instance, forWrite);
                wrote = current.wrote || writes;
                // Not ordered after the hand-off, so it may overlap the accesses before it, back
                // to the latest earlier hand-off it is ordered after (#792): from here on the
                // lockset and the writes are those since that one, or the whole window's when it
                // is ordered after none. An access ordered after a hand-off is ordered after every
                // one before it, through the owner that took over there, so walking back, the
                // first it is ordered after is the latest. The owner's own access, made by the
                // caller, walks nowhere: it follows, in program order, the access with which it
                // took the instance over at the latest hand-off, and a walk only ever moves back
                // from there. Its clock may no longer show that, once it holds more threads than
                // a clock keeps and has dropped the previous owner (#821). Another thread has no
                // such access to lean on, only its clock, so once that clock has dropped the owner
                // of the hand-off it follows, it falls back further than it needs to (#830).
                boolean ownersOwn = threadId == owner && stamp != null;
                while (!ownersOwn && handOff != null
                        && !HappensBefore.ordered(handOff.owner, handOff.stamp, threadId, stamp)) {
                    HandOff passed = handOff;
                    handOff = passed.previous;
                    if (handOff == null) {
                        locks = windowLocks;
                        wrote = windowWrote;
                    } else {
                        locks = retain(locks, passed.locksBefore);
                        wrote = wrote || passed.wroteBefore;
                    }
                }
            }
            if (shared == current.shared
                    && owner == current.owner
                    && ownerStamp == current.ownerStamp // NOPMD CompareObjectsWithEquals - a clock is replaced, never mutated
                    && locks == current.locks // NOPMD CompareObjectsWithEquals - intersect returns its input when nothing dropped
                    && windowLocks == current.windowLocks // NOPMD CompareObjectsWithEquals - as above
                    && handOff == current.handOff // NOPMD CompareObjectsWithEquals - a hand-off is replaced, never mutated
                    && wrote == current.wrote
                    && windowWrote == current.windowWrote
                    && readers == current.readers // NOPMD CompareObjectsWithEquals - with() returns itself when nothing changed
                    && writer == current.writer
                    && writeStamp == current.writeStamp // NOPMD CompareObjectsWithEquals - a clock is replaced, never mutated
                    && ownLocks == current.ownLocks // NOPMD CompareObjectsWithEquals - intersect returns its input when nothing dropped
                    && ownWrote == current.ownWrote
                    && segments == current.segments) { // NOPMD CompareObjectsWithEquals - a segment is replaced, never mutated
                return current;
            }
            return new Window(current.key, owner, ownerStamp, shared, locks, windowLocks,
                    handOff, wrote, windowWrote, readers, writer, writeStamp, ownLocks, ownWrote,
                    segments);
        }

        /**
         * {@return the latest of the owner's earlier clocks the access by {@code threadId} at
         * {@code stamp} is ordered after, or {@code null} for none}
         *
         * <p>Newest first, so the first one ordered is the latest: the owner's clock only grows,
         * and an access ordered after a later one is ordered after every one before it.
         */
        private static @Nullable Segment latestOrderedBefore(@Nullable Segment segments, long owner,
                                                             long threadId,
                                                             HappensBefore.@Nullable Stamp stamp) {
            if (stamp == null) {
                return null;
            }
            for (Segment segment = segments; segment != null; segment = segment.previous) {
                if (HappensBefore.ordered(owner, segment.stamp, threadId, stamp)) {
                    return segment;
                }
            }
            return null;
        }

        private static int[] probe(int @Nullable [] candidate, @Nullable Object instance,
                                   boolean forWrite) {
            return instance == null ? HeldLocks.NONE : HeldLocks.intersect(candidate, instance, forWrite);
        }

        /**
         * {@return whether one round saw this instance accessed by more than one thread, at least
         * once for a write, with no lock held at every one of that round's accesses}
         *
         * <p>This is the family's verdict. Two threads in different rounds never overlapped,
         * because the runner finishes one round before it starts the next, so neither the thread
         * count nor the lockset is carried across a round boundary. The same goes for a take of
         * the instance ({@link Scope#ownershipTaken(Object)}): the owner before it and the owner
         * after it are judged apart. A thread whose access the {@link HappensBefore} model orders
         * after every earlier access of its window is not a second thread either; it took the
         * instance over, and the lockset starts again at its access for as long as every later
         * access is ordered after the hand-off, and at the latest earlier hand-off a later access
         * is ordered after once one is not. A window whose accesses all read is not shared
         * (#787), and a write before a hand-off does not count against reads ordered after it.
         * Once true it stays true.
         */
        final boolean sawUnguardedSharing() {
            return unguardedSharing;
        }

        /**
         * {@return whether one round's accesses to this instance had no lock common to all of
         * them, however many threads made them}
         *
         * <p>For a detector whose finding does not need a second thread but whose lockset must
         * not span rounds: the runner finishes one round before it starts the next, so a
         * different lock in each round is consistent locking, and two locks inside one round
         * are not, unless an ordered hand-off separates them: this reads the lockset the sharing
         * verdict does, which starts again at a hand-off (#792). Rounds and takes split windows
         * exactly as for {@link #sawUnguardedSharing()}. With no context installed the whole run
         * is one round, and but for ordered hand-offs this answers what
         * {@link #sawUnguardedAccess()} does. Once true it stays true.
         */
        final boolean sawUnguardedRound() {
            return unguardedRound;
        }

        /**
         * {@return whether no single lock was held across every recorded access}
         *
         * <p>An instance that has never been accessed reads as guarded, which is correct: with
         * no access there is no hazard to report. The name is unchanged from when this was a
         * guard-on-self boolean, because that is still exactly what it answers for callers - the
         * question just got a better model behind it.
         *
         * <p>This intersection spans the whole run and says nothing about how many threads took
         * part, or about rounds. A detector that reports sharing asks
         * {@link #sawUnguardedSharing()} instead, and one whose finding does not need a second
         * thread asks {@link #sawUnguardedRound()}.
         */
        final boolean sawUnguardedAccess() {
            int[] current = candidateLocks.get();
            return current != null && current.length == 0;
        }

        /**
         * {@return how many locks were held across every recorded access}
         *
         * <p>For reports and tests that want to say which side of the line an instance fell on.
         */
        final int commonLockCount() {
            int[] current = candidateLocks.get();
            return current == null ? 0 : current.length;
        }

        /** {@return the surviving candidate lock ids, or {@code null} before any access} */
        final int @Nullable [] lockSurvivors() {
            return candidateLocks.get();
        }
    }

    /**
     * The distinct threads a detector counts for its own condition or its report, kept one round
     * at a time.
     *
     * <p>The family verdict is per round, and a thread count a detector keeps beside it has to be
     * taken in the same frame. Kept across the run, two threads that each did their part in a
     * different round, which never overlapped, satisfy "more than one thread" together, and the
     * report prints a count that grows with the number of rounds: with virtual threads every body
     * execution is a fresh thread (#748). Rounds come from the same {@link Scope} the verdict
     * reads, so with none bound the whole run is one round, as before.
     *
     * <p>Lock-free, like the rest of the record path. The first thread of a later round replaces
     * the current round by compare-and-set, which costs one {@link Round} per instance per round;
     * a thread still recording from an older round joins the newer one, the direction that can
     * only add to a count. Only the round in progress, the busiest round and the round a finding
     * came from are kept, so memory does not grow with the rounds.
     */
    static final class RoundThreads {

        /** One round's threads. Its sets stop growing once the round is over. */
        static final class Round {

            final int number;
            private final Set<Long> ids = ConcurrentHashMap.newKeySet();
            private final Set<String> names = ConcurrentHashMap.newKeySet();

            Round(int number) {
                this.number = number;
            }

            /** {@return how many distinct threads this round recorded} */
            int size() {
                return ids.size();
            }

            boolean contains(long threadId) {
                return ids.contains(threadId);
            }

            /**
             * {@return the live set of thread names, in the order a report has always listed them;
             * an unnamed thread is listed as {@code #id}, as {@link ReportSections#threadLabel}
             * does}
             */
            Set<String> names() {
                return names;
            }
        }

        private final AtomicReference<@Nullable Round> current = new AtomicReference<>();
        private final AtomicReference<@Nullable Round> busiest = new AtomicReference<>();
        private final AtomicReference<@Nullable Round> finding = new AtomicReference<>();

        /**
         * Records {@code thread} in the calling thread's round.
         *
         * @param thread the thread the access is attributed to
         * @return the round it was recorded in
         */
        Round add(Thread thread) {
            Round round = roundFor(roundNow());
            long id = thread.threadId();
            if (addThreadId(round.ids, id)) {
                // Named once, on the thread's first access in the round and while it is alive:
                // an unnamed thread, which includes every default virtual thread, goes by its id,
                // or all of them would share one blank entry (#798).
                String name = thread.getName();
                round.names.add(name.isEmpty() ? "#" + id : name);
            }
            Round top = busiest.get();
            while (top != round // NOPMD CompareObjectsWithEquals - one Round per round, by identity
                    && (top == null || round.size() > top.size())) {
                if (busiest.compareAndSet(top, round)) {
                    break;
                }
                top = busiest.get();
            }
            return round;
        }

        /**
         * {@return the calling thread's round, or {@code null} when no thread has been recorded in
         * it yet}
         */
        @Nullable Round inCurrentRound() {
            Round round = current.get();
            return round != null && round.number >= roundNow() ? round : null;
        }

        /**
         * {@return the calling thread's round, started without recording a thread when none has
         * been recorded in it yet}
         *
         * <p>For an event a detector judges against the threads of its round without counting its
         * own thread among them: the threads recorded later in the round join the same
         * {@link Round}, and its sets are complete once the round is over (#784).
         */
        Round current() {
            return roundFor(roundNow());
        }

        /**
         * Marks {@code round} as the one a finding came from; the first mark wins, so the report
         * names the round that first raced.
         *
         * @param round the round to report
         */
        void markFinding(Round round) {
            if (finding.get() == null) {
                finding.compareAndSet(null, round);
            }
        }

        /**
         * {@return the round a report should count: the one marked by {@link #markFinding}, else
         * the round that saw the most threads; {@code null} before any thread was recorded}
         */
        @Nullable Round reported() {
            Round marked = finding.get();
            return marked != null ? marked : busiest.get();
        }

        /** {@return how many threads {@link #reported()} saw, 0 before any was recorded} */
        int reportedSize() {
            Round round = reported();
            return round == null ? 0 : round.size();
        }

        private Round roundFor(int number) {
            Round round = current.get();
            while (round == null || round.number < number) {
                Round next = new Round(number);
                if (current.compareAndSet(round, next)) {
                    return next;
                }
                round = current.get();
            }
            return round;
        }

        /**
         * {@return the calling thread's round on the bound {@link Scope}'s clock, or 0 with none
         * bound, so a detector driven without a context sees the whole run as one round}
         */
        static int roundNow() {
            Scope scope = Scope.current();
            return scope == null ? 0 : scope.round();
        }
    }

    /**
     * A tracked instance that also remembers which threads touched it, and owns the family's core
     * rule: a finding needs more than one thread <em>and</em> an access no lock covered, both
     * within one round (see {@link TrackedInstance#sawUnguardedSharing()}). The rule
     * was hand-written per detector in three spellings, and the lock-awareness rollout had to
     * visit every copy (#700).
     *
     * <p>The threads are kept per round ({@link RoundThreads}), and a report counts and names the
     * threads of the round the finding came from, not every thread of the run (#748).
     */
    abstract static class ThreadTrackedInstance extends TrackedInstance {

        private final RoundThreads threads = new RoundThreads();

        /**
         * Records one access to {@code instance} by {@code thread}: the lock probe and the round
         * verdict, as {@link #noteAccess(Object, boolean, long)} does, and the thread for the
         * report. Call it on the accessing thread; the probe asks the caller.
         *
         * @param instance the shared instance being accessed
         * @param thread   the thread the access is attributed to
         */
        final void noteAccess(@Nullable Object instance, Thread thread) {
            noteAccess(instance, true, thread);
        }

        /**
         * {@link #noteAccess(Object, Thread)}, saying whether the access is a write, for the
         * detectors whose reads a shared-mode lock can guard.
         *
         * @param instance the shared instance being accessed
         * @param forWrite whether the access mutates the instance
         * @param thread   the thread the access is attributed to
         */
        final void noteAccess(@Nullable Object instance, boolean forWrite, Thread thread) {
            noteAccess(instance, forWrite, thread.threadId());
            RoundThreads.Round round = threads.add(thread);
            // The access that latches the verdict is recorded in the round that raced, so the
            // first mark names it; later rounds cannot move it.
            if (sawUnguardedSharing()) {
                threads.markFinding(round);
            }
        }

        /**
         * {@return how many threads the round that produced the finding saw, or, with no finding,
         * the busiest round}
         */
        final int threadCount() {
            return threads.reportedSize();
        }

        /**
         * {@return the live set of names of the threads {@link #threadCount()} counts, in the order
         * a report has always listed them}
         */
        final Set<String> threadNames() {
            RoundThreads.Round round = threads.reported();
            return round == null ? Set.of() : round.names();
        }

        /**
         * {@return whether this instance is a finding: shared within one round, and not
         * serialised by any lock there}
         */
        final boolean sharedAndUnguarded() {
            return sawUnguardedSharing();
        }
    }
}
