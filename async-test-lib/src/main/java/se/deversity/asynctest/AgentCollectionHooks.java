package se.deversity.asynctest;

import java.lang.reflect.Field;
import java.util.AbstractMap;
import java.util.AbstractQueue;
import java.util.AbstractSet;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.BitSet;
import java.util.Deque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.NoSuchElementException;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.BlockingDeque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.diagnostics.AtomicMapUpdateTokens;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.HeldLocks;
import se.deversity.asynctest.diagnostics.BlockingQueueDetector;
import se.deversity.asynctest.diagnostics.NonAtomicConcurrentMapUpdateDetector;
import se.deversity.asynctest.diagnostics.SharedCollectionDetector;
import se.deversity.asynctest.diagnostics.SynchronizedCollectionIterationDetector;
import se.deversity.asynctest.diagnostics.UnmodifiableViewBackingMutationDetector;
import se.deversity.asynctest.telemetry.TelemetryRegistry;
import se.deversity.asynctest.telemetry.ControlledSchedule;
import se.deversity.asynctest.telemetry.Perturbation;
import se.deversity.vibetags.annotations.AIContract;

/**
 * Weave targets for the agent's {@code collections=true} mode: record a collection access, then
 * perform it.
 *
 * <h2>Why these exist as methods</h2>
 *
 * <p>The agent's other hook, {@code TelemetryRegistry.recordAccess}, carries a field name and a
 * thread id. That is enough for the detectors that reason about fields, and useless to the ones
 * keyed by <em>instance</em>: {@link SharedCollectionDetector} and its siblings need the object
 * itself, because the lockset that decides whether an access was guarded is computed against that
 * instance. Nothing in the agent's stream carried an instance, which is why a class that keeps its
 * state in a {@code HashMap} recorded nothing at all no matter how many threads raced on it.
 *
 * <p>Capturing a receiver mid-expression is the whole difficulty: at the call site the stack holds
 * {@code [receiver, args...]}, so reaching the receiver means spilling the arguments. Substituting
 * the invocation with a static whose <em>first parameter is the receiver</em> lets Byte Buddy emit
 * that shape, costs no array and no boxing, and keeps the stack depth of the original call.
 *
 * <p>Each method here must therefore mirror one invocation shape exactly, receiver first, and must
 * end by performing the original call. A hook that swallows the call would silently change the
 * behaviour of the code under test, which is the one thing a test library may never do.
 *
 * @since 1.9.8
 */
@API(status = Status.INTERNAL)
@AIContract(reason = "Called from bytecode the agent rewrites, not from source: the method names and erased signatures are matched by CollectionAccessWeaver and cannot change independently of it. Every hook must end by performing the original operation and must never throw on the recording path - it runs inside the user's code, so an exception here surfaces as a failure in their test. Recording is best-effort by design: no context, a disabled detector, or a type the library knows is thread-safe all mean record nothing and delegate. A queue offer or take hook with a trailing Object parameter is the variant the weaver calls with the enclosing method's own monitor: this in an instance method, the class in a static synchronized one. A synchronized method holds it with no instruction to say so (#796), and a helper that method calls holds it too (#751), so the hook counts it among the held locks exactly when Thread.holdsLock says so, and the two-argument form delegates with null.")
public final class AgentCollectionHooks {

    /**
     * Whether a queue's {@code addAll} is the one {@link AbstractQueue} declares, a loop over its
     * own {@code add}, which {@link #addEach} can run in its place with the same calls (#806).
     *
     * <p>A queue that implements {@code addAll} itself, {@code ConcurrentLinkedQueue} or
     * {@code LinkedBlockingDeque}, may insert the batch in a way no loop here reproduces, so it
     * keeps its own call. Reflection is asked once per class; a failure to ask answers no.
     */
    private static final ClassValue<Boolean> ADDS_ONE_BY_ONE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("addAll", Collection.class).getDeclaringClass()
                        == AbstractQueue.class;
            } catch (NoSuchMethodException | SecurityException e) {
                return Boolean.FALSE;
            }
        }
    };

    private AgentCollectionHooks() {
    }

    /**
     * Records one access, unless the receiver's own type already answers for thread safety.
     *
     * <p>A {@code ConcurrentHashMap} synchronizes inside {@code java.util.concurrent}, where the
     * agent weaves nothing, and a {@code Collections.synchronizedMap} wrapper takes a monitor the
     * same way. Neither emits anything the lockset can see, so every access to them would look
     * unguarded and every shared one would be reported. Reading the concrete type here is the same
     * answer {@code ConcurrentModificationDetector} already gives for the same reason, and it is
     * confined to the agent-fed path: a caller that records such a collection by hand asked for it
     * and still gets it.
     */
    static void record(@Nullable Object receiver, String operation, boolean isWrite) {
        if (receiver == null) {
            return;
        }
        if (isWrite) {
            // Ahead of the type checks below: a late put into a ConcurrentHashMap is still late (#2186).
            AgentDeadlineHooks.written(receiver, false, operation);
        }
        boolean locking = receiver instanceof java.util.Hashtable || synchronizedWrapper(receiver);
        if (locking || receiver instanceof java.util.Vector) {
            // What the call runs in woven code runs under a monitor java.util enters unseen (#1610, #2269).
            SharedCollectionDetector.wrapperCallStarting(receiver);
        }
        if (locking) {
            // Which threads use a wrapper, or the map its views lock, decides whether an
            // iteration of it without the lock had anyone to race with (#1608).
            SynchronizedCollectionIterationDetector iterations =
                    AsyncTestContext.currentSynchronizedCollectionIterationDetector();
            if (iterations != null) {
                iterations.agentTouched(receiver);
            }
        }
        // What the receiver's own type promises. A ConcurrentMap or a BlockingQueue is a contract
        // its implementor has to keep, wherever it lives: Guava's cache implements ConcurrentMap
        // and guards itself with striped locks, so an Eraser intersection over the whole structure
        // is empty however correct it is. Asking the interface rather than the package name is
        // both narrower and more general than a prefix, and it covers a user's own implementation.
        if (receiver instanceof java.util.concurrent.ConcurrentMap
                || receiver instanceof java.util.concurrent.BlockingQueue
                || receiver instanceof BlockingDeque
                // The legacy synchronized collections: every method takes the instance's own
                // monitor, inside java.util where no MONITORENTER is woven and before this hook
                // could probe it.
                || receiver instanceof java.util.Hashtable
                || receiver instanceof java.util.Vector) {
            return;
        }
        String type = receiver.getClass().getName();
        if (type.startsWith("java.util.concurrent.")
                || type.startsWith("java.util.Collections$Synchronized")) {
            return;
        }
        if (type.endsWith("SetFromMap") && isSetOverASafeMap(receiver)) {
            return;
        }
        if (!UnweavableState.isInheritedBy(receiver.getClass())) {
            return;
        }
        UnmodifiableViewBackingMutationDetector views =
                AsyncTestContext.currentUnmodifiableViewBackingMutationDetector();
        if (views != null) {
            views.agentAccess(receiver, operation, isWrite); // which may be a view of another collection (#2323)
        }
        SharedCollectionDetector detector = AsyncTestContext.currentSharedCollectionDetector();
        if (detector == null) {
            return;
        }
        // The label is the receiver's type name, which Class already holds: deriving a prettier
        // one would allocate a string on a path that runs inside the code under test. Findings are
        // keyed by instance identity regardless, so the label is only what the report prints.
        if (isWrite) {
            detector.recordWrite(receiver, type, operation);
        } else {
            detector.recordRead(receiver, type, operation);
        }
    }

    /** The class {@code Collections.newSetFromMap} and {@code newSequencedSetFromMap} return. */
    static final String SET_FROM_MAP_CLASS = "java.util.Collections$SetFromMap";

    /** Its field holding the map the set keeps its elements in. */
    static final String SET_FROM_MAP_FIELD = "m";

    private static volatile @Nullable Field setFromMapField;

    /**
     * Whether {@code receiver} is a {@code Collections.newSetFromMap} set over a map that
     * synchronizes itself, which makes the set as safe as the map (#1690).
     *
     * <p>The field is in {@code java.util}, which the agent opens to this library under collection
     * weaving. When it cannot be read, the answer is no and the set is recorded as before. The
     * field is looked up again until it can be used, since the agent may attach later.
     */
    private static boolean isSetOverASafeMap(Object receiver) {
        Field field = setFromMapField;
        try {
            if (field == null) {
                field = Class.forName(SET_FROM_MAP_CLASS).getDeclaredField(SET_FROM_MAP_FIELD);
                if (!field.trySetAccessible()) {
                    return false;
                }
                setFromMapField = field;
            }
            return field.getDeclaringClass().isInstance(receiver)
                    && field.get(receiver) instanceof Map<?, ?> map && selfSynchronized(map);
        } catch (ReflectiveOperationException | RuntimeException e) { // NOPMD - unreadable keeps the old answer
            return false;
        }
    }

    /**
     * Whether each call on {@code map} is atomic on its own, so that only a pair of calls can race.
     *
     * <p>These are the maps {@link #record} skips, and the ones the check-then-act feed watches: a
     * {@code ConcurrentMap}, a {@code Hashtable}, or a {@code Collections.synchronized*} wrapper,
     * which takes its monitor inside each call and releases it before the next. A plain map races
     * on every call, which the shared-collection detector already reports, so pairing its calls
     * too would report one bug twice.
     */
    private static boolean selfSynchronized(Map<?, ?> map) {
        return map instanceof java.util.concurrent.ConcurrentMap
                || map instanceof java.util.Hashtable
                || map.getClass().getName().startsWith("java.util.Collections$Synchronized");
    }

    /**
     * Hands a {@code containsKey} or {@code get} on a self-synchronized map to the check-then-act
     * detector as the check half of a pair.
     *
     * @param receiver the map
     * @param key      the key read
     * @param absent   whether the call found the key absent
     * @param read     whether the call was a {@code get}
     */
    private static void checkHalf(Map<Object, Object> receiver, @Nullable Object key, boolean absent,
                                  boolean read) {
        NonAtomicConcurrentMapUpdateDetector detector =
                AsyncTestContext.currentNonAtomicConcurrentMapUpdateDetector();
        if (detector == null) {
            return;
        }
        if (absent) {
            detector.agentMissed(receiver, key);
        } else {
            detector.agentFound(receiver, key);
        }
        if (selfSynchronized(receiver)) {
            detector.agentCheck(receiver, key, absent, read);
        }
    }

    /**
     * Hands a {@code size} or {@code isEmpty} on a self-synchronized map to the check-then-act
     * detector as a check that names no key (#1249).
     *
     * @param receiver the map
     * @param isEmpty  whether the call was {@code isEmpty}
     */
    private static void keylessCheck(Map<Object, Object> receiver, boolean isEmpty) {
        NonAtomicConcurrentMapUpdateDetector detector =
                AsyncTestContext.currentNonAtomicConcurrentMapUpdateDetector();
        if (detector != null && selfSynchronized(receiver)) {
            detector.agentSizeCheck(receiver, isEmpty);
        }
    }

    /**
     * Hands a {@code put} or {@code remove} on a self-synchronized map to the check-then-act
     * detector, which pairs it with the thread's last check on the same map and key.
     *
     * @param receiver the map
     * @param key      the key acted on
     * @param value    the value put, {@code null} for a remove
     * @param remove   whether the call was a {@code remove}
     */
    private static void actHalf(Map<Object, Object> receiver, @Nullable Object key,
                                @Nullable Object value, boolean remove) {
        NonAtomicConcurrentMapUpdateDetector detector =
                AsyncTestContext.currentNonAtomicConcurrentMapUpdateDetector();
        if (detector == null) {
            return;
        }
        if (!remove) {
            detector.agentStored(receiver, key, detector.agentNow());
        }
        if (selfSynchronized(receiver)) {
            detector.agentAct(receiver, key, value, remove);
        }
    }

    /**
     * Hands a {@code putIfAbsent} on a self-synchronized map to the check-then-act detector, which
     * consumes this thread's miss of that key and, when the call was refused, counts the value built
     * on it that lost (#2008).
     *
     * @param receiver the map
     * @param key      the key offered
     * @param value    the value offered
     * @param present  what the call returned, {@code null} when it stored {@code value}
     * @param before   what {@link #invalidationsSoFar} gave before the call
     */
    private static void putIfAbsentHalf(Map<Object, Object> receiver, @Nullable Object key,
                                        @Nullable Object value, @Nullable Object present, long before) {
        NonAtomicConcurrentMapUpdateDetector detector =
                AsyncTestContext.currentNonAtomicConcurrentMapUpdateDetector();
        if (detector == null) {
            return;
        }
        if (present == null) {
            detector.agentStored(receiver, key, before);
        } else {
            detector.agentMissSettled(receiver, key);
        }
        if (selfSynchronized(receiver)) {
            detector.agentPutIfAbsent(receiver, key, value, present);
        }
    }

    /**
     * {@return the detector that counts creations and removals on {@code receiver} for the
     * removals that outnumber the entries there were (#2033), or {@code null} for none}: only a
     * self-synchronized map. Asked before the map is called, so the round is read then too.
     */
    private static @Nullable NonAtomicConcurrentMapUpdateDetector claimsFor(Map<Object, Object> receiver) {
        NonAtomicConcurrentMapUpdateDetector detector =
                AsyncTestContext.currentNonAtomicConcurrentMapUpdateDetector();
        return detector != null && selfSynchronized(receiver) ? detector : null;
    }

    /** Tells the count of #2033 that {@code receiver} took a write that may create an entry it does not count. */
    private static void claimsUntracked(Map<Object, Object> receiver) {
        NonAtomicConcurrentMapUpdateDetector detector =
                AsyncTestContext.currentNonAtomicConcurrentMapUpdateDetector();
        if (detector != null && selfSynchronized(receiver)) {
            detector.agentClaimsUntracked(receiver);
        }
    }

    /**
     * Whether a collection held as {@code map}'s value is followed for a member a conditional
     * removal loses (#1955): only a map whose {@code get} has no effect, so the extra read before a
     * conditional removal changes nothing (#2103, {@link NonAtomicConcurrentMapUpdateDetector#followsValuesOf}).
     */
    private static boolean followsValues(Map<?, ?> map) {
        return NonAtomicConcurrentMapUpdateDetector.followsValuesOf(map);
    }

    /**
     * Tells the check-then-act detector which collection the calling thread read out of a followed
     * map (#1955, #2103), so an add to it and a later conditional removal of its entry can be
     * judged.
     */
    private static void valueSeen(Map<Object, Object> receiver, @Nullable Object key, @Nullable Object value) {
        if (!(value instanceof Collection<?>)) {
            return;
        }
        NonAtomicConcurrentMapUpdateDetector detector =
                AsyncTestContext.currentNonAtomicConcurrentMapUpdateDetector();
        if (detector != null && followsValues(receiver)) {
            detector.agentValueSeen(receiver, key, value);
        }
    }

    /**
     * Tells the check-then-act detector about an add to a collection, before it stores (#1955).
     * Package-private for the {@code BlockingQueue} hooks in {@link AgentConcurrencyUtilHooks} (#2102).
     */
    static void elementAdding(Collection<Object> receiver, @Nullable Object element) {
        addingFuture(receiver, element);
        NonAtomicConcurrentMapUpdateDetector detector =
                AsyncTestContext.currentNonAtomicConcurrentMapUpdateDetector();
        if (detector != null) {
            detector.agentElementAdding(receiver, element);
        }
    }

    /**
     * Tells the check-then-act detector that a {@code poll} or {@code peek} found {@code head} in a
     * queue (#2115): an earlier emptiness check of this thread's no longer decides a removal.
     */
    static void headSeen(Collection<Object> receiver, @Nullable Object head) {
        if (head == null) return;
        NonAtomicConcurrentMapUpdateDetector detector =
                AsyncTestContext.currentNonAtomicConcurrentMapUpdateDetector();
        if (detector != null) {
            detector.agentEmptinessSeen(receiver, false, -1);
        }
    }

    /**
     * Tells the check-then-act detector about an {@code addAll}, right before it stores (#2102). One
     * mark, for the first element: the detector keeps one add per thread, and every element of the
     * batch goes in together. The detector reads the source only when it follows the receiver. Each
     * future of the batch is told on its own ({@link #addingFutures}), since each can be left pending.
     */
    private static void addingFirstOf(Collection<Object> receiver, @Nullable Collection<?> elements) {
        addingFutures(receiver, elements);
        NonAtomicConcurrentMapUpdateDetector detector =
                AsyncTestContext.currentNonAtomicConcurrentMapUpdateDetector();
        if (detector != null) {
            detector.agentElementsAdding(receiver, elements); // reads elements only for a followed receiver
        }
    }

    /** {@return whether {@code collection} is one of the {@code Collections.synchronized*} wrappers} */
    static boolean synchronizedWrapper(Object collection) {
        return collection.getClass().getName().startsWith("java.util.Collections$Synchronized");
    }

    /** Tells the iteration detector what a {@code contains} on a synchronized list found (#1159). */
    private static void checkedSynchronizedList(Collection<?> receiver, @Nullable Object element,
                                                boolean found) {
        if (receiver instanceof List && synchronizedWrapper(receiver)) {
            SynchronizedCollectionIterationDetector detector =
                    AsyncTestContext.currentSynchronizedCollectionIterationDetector();
            if (detector != null) {
                detector.agentContains(receiver, element, found);
            }
        }
    }

    /** Tells the iteration detector about an {@code add} on a synchronized list (#1159). */
    private static void addingToSynchronizedList(Collection<?> receiver, @Nullable Object element) {
        if (receiver instanceof List && synchronizedWrapper(receiver)) {
            SynchronizedCollectionIterationDetector detector =
                    AsyncTestContext.currentSynchronizedCollectionIterationDetector();
            if (detector != null) {
                detector.agentAdd(receiver, element);
            }
        }
    }

    /**
     * Hands an iteration of a synchronized wrapper to its detector, which knows its monitor.
     *
     * @param collection what is iterated
     * @param wholly     whether one call does the whole walk, which the wrapper then makes under its
     *                   monitor: {@code forEach} and {@code toArray}, unlike {@code iterator} and {@code stream} (#2269)
     */
    private static void iterated(Object collection, boolean wholly) {
        // Walking a collection reads all of it: beside another thread's add, that is the concurrent
        // modification race, and without this read SharedCollectionDetector saw one writer (#1052).
        // record() skips the types that synchronize themselves, as it does for every other call.
        record(collection, "iterator", false);
        MapWalkHooks.used(collection, true);
        if (wholly || !synchronizedWrapper(collection)) {
            return;
        }
        SynchronizedCollectionIterationDetector detector =
                AsyncTestContext.currentSynchronizedCollectionIterationDetector();
        if (detector != null) {
            detector.agentIteration(collection, Thread.currentThread());
        }
    }

    /** Tells the iteration detector that {@code view} came out of the synchronized map {@code owner}, and any walk of it (#2013). */
    private static <V> V viewOf(V view, Map<Object, Object> owner) {
        MapWalkHooks.walked(owner, view);
        if (view != null && synchronizedWrapper(owner)) {
            SynchronizedCollectionIterationDetector detector =
                    AsyncTestContext.currentSynchronizedCollectionIterationDetector();
            if (detector != null) {
                detector.recordView(view, owner);
            }
        } else if (view != null && !HappensBefore.publishesElements(owner)) {
            HappensBefore.viewTaken(view, owner);
        }
        return view;
    }

    /**
     * Weaves {@code Iterable.iterator()}, the call a for-each loop compiles to: an iteration of a
     * {@code Collections.synchronized*} wrapper is judged against the monitor it needs held.
     *
     * <p>Over a container that orders what passes through it, the iterator returned wraps the
     * container's own and tells the happens-before model about each element as it hands it out
     * (#1294). It delegates every call, so it behaves as the original does, but it is not the
     * original's class. Any other iterable gets its own iterator back.
     *
     * @param receiver the iterable
     * @return its iterator
     * @since 1.13.2
     */
    public static Iterator<Object> iterableIterator(Iterable<Object> receiver) {
        ControlledSchedule.point();
        iterated(receiver, false);
        AgentSharedInstanceHooks.loaderWalked(receiver, "iterator");
        return ReceivingIterators.receivingIterator(receiver, receiver.iterator());
    }

    /**
     * Weaves {@code Collection.stream()}, which walks the backing collection as an iterator does.
     *
     * @param receiver the collection
     * @return its stream
     * @since 1.13.2
     */
    public static java.util.stream.Stream<Object> collectionStream(Collection<Object> receiver) {
        ControlledSchedule.point();
        iterated(receiver, false);
        return ReceivingIterators.receivingStream(receiver, receiver.stream());
    }

    /**
     * Weaves {@code Map.keySet()}: a view of a synchronized map is remembered with the map, whose
     * monitor guards iterating it.
     *
     * @param receiver the map
     * @return its key set
     * @since 1.13.2
     */
    public static Set<Object> mapKeySet(Map<Object, Object> receiver) {
        ControlledSchedule.point();
        return viewOf(receiver.keySet(), receiver);
    }

    /**
     * Weaves {@code Map.values()}, as {@link #mapKeySet}.
     *
     * @param receiver the map
     * @return its values
     * @since 1.13.2
     */
    public static Collection<Object> mapValues(Map<Object, Object> receiver) {
        ControlledSchedule.point();
        return viewOf(receiver.values(), receiver);
    }

    /**
     * Weaves {@code Map.entrySet()}, as {@link #mapKeySet}.
     *
     * @param receiver the map
     * @return its entry set
     * @since 1.13.2
     */
    public static Set<Map.Entry<Object, Object>> mapEntrySet(Map<Object, Object> receiver) {
        ControlledSchedule.point();
        return viewOf(receiver.entrySet(), receiver);
    }

    /**
     * Weaves {@code Iterable.forEach}, a walk of the collection like a for-each loop: over a
     * container that orders what passes through it, each element is received before the action
     * sees it (#1294).
     *
     * @param receiver the iterable
     * @param action   the action to run on each element
     */
    public static void iterableForEach(Iterable<Object> receiver,
                                       Consumer<Object> action) {
        ControlledSchedule.point();
        iterated(receiver, true);
        AgentSharedInstanceHooks.loaderWalked(receiver, "forEach");
        Consumer<Object> receiving = action == null ? null : ReceivingIterators.receiving(receiver);
        receiver.forEach(receiving == null ? action : receiving.andThen(action));
    }

    /**
     * As {@link #receive(Object)}, of an element that a walk of {@code container} handed out: a future that a completion
     * service put into its queue comes after the work behind it (#2298).
     */
    static void receive(Object container, @Nullable Object element) {
        receive(element);
        AgentConcurrencyUtilHooks.tookFrom(container, element);
    }

    /**
     * Receives an element a walk over an ordering container handed out. A map entry stands for
     * its key and value, which are what the walk reads next, so both are received with it: the
     * values of an iterated {@code entrySet()} (#1294).
     */
    static void receive(@Nullable Object element) {
        HappensBefore.acquire(element);
        if (element instanceof Map.Entry<?, ?> entry) {
            receiveEntry(entry);
        }
    }

    /** Receives what {@code entry} maps, and nothing when the entry no longer says. */
    private static void receiveEntry(Map.Entry<?, ?> entry) {
        try {
            HappensBefore.acquire(entry.getKey());
            HappensBefore.acquire(entry.getValue());
        } catch (IllegalStateException removed) { // NOPMD EmptyCatchBlock - the entry left its map
            // Map.Entry allows an entry whose mapping was removed to refuse; nothing to receive.
        }
    }

    /**
     * A navigation read's entry from a map that orders what passes through it: its key and
     * value are received, as a {@code get} receives the value (#1294). Under a lock, so is the value
     * of a plain map's (#1752).
     */
    private static Map.@Nullable Entry<Object, Object> receivedEntry(
            Object receiver, Map.@Nullable Entry<Object, Object> entry) {
        if (entry != null && HappensBefore.publishesElements(receiver)) {
            receiveEntry(entry);
        } else if (entry != null && HappensBefore.holdsAnyLock()) {
            received(receiver, entry.getValue());
        }
        return entry;
    }

    /**
     * Weaves {@code NavigableMap.firstEntry}, a read (#1294).
     *
     * @param receiver the map
     * @return its first entry, or null
     */
    public static Map.@Nullable Entry<Object, Object> navigableFirstEntry(NavigableMap<Object, Object> receiver) {
        ControlledSchedule.point();
        record(receiver, "firstEntry", false);
        return receivedEntry(receiver, receiver.firstEntry());
    }

    /**
     * Weaves {@code NavigableMap.lastEntry}, a read (#1294).
     *
     * @param receiver the map
     * @return its last entry, or null
     */
    public static Map.@Nullable Entry<Object, Object> navigableLastEntry(NavigableMap<Object, Object> receiver) {
        ControlledSchedule.point();
        record(receiver, "lastEntry", false);
        return receivedEntry(receiver, receiver.lastEntry());
    }

    /**
     * Weaves {@code NavigableMap.floorEntry}, a read (#1294).
     *
     * @param receiver the map
     * @param key      the key to search from
     * @return the entry at or below {@code key}, or null
     */
    public static Map.@Nullable Entry<Object, Object> navigableFloorEntry(NavigableMap<Object, Object> receiver,
                                                                         Object key) {
        ControlledSchedule.point();
        record(receiver, "floorEntry", false);
        return receivedEntry(receiver, receiver.floorEntry(key));
    }

    /**
     * Weaves {@code NavigableMap.ceilingEntry}, a read (#1294).
     *
     * @param receiver the map
     * @param key      the key to search from
     * @return the entry at or above {@code key}, or null
     */
    public static Map.@Nullable Entry<Object, Object> navigableCeilingEntry(NavigableMap<Object, Object> receiver,
                                                                           Object key) {
        ControlledSchedule.point();
        record(receiver, "ceilingEntry", false);
        return receivedEntry(receiver, receiver.ceilingEntry(key));
    }

    /**
     * Weaves {@code NavigableMap.lowerEntry}, a read (#1294).
     *
     * @param receiver the map
     * @param key      the key to search from
     * @return the entry strictly below {@code key}, or null
     */
    public static Map.@Nullable Entry<Object, Object> navigableLowerEntry(NavigableMap<Object, Object> receiver,
                                                                         Object key) {
        ControlledSchedule.point();
        record(receiver, "lowerEntry", false);
        return receivedEntry(receiver, receiver.lowerEntry(key));
    }

    /**
     * Weaves {@code NavigableMap.higherEntry}, a read (#1294).
     *
     * @param receiver the map
     * @param key      the key to search from
     * @return the entry strictly above {@code key}, or null
     */
    public static Map.@Nullable Entry<Object, Object> navigableHigherEntry(NavigableMap<Object, Object> receiver,
                                                                          Object key) {
        ControlledSchedule.point();
        record(receiver, "higherEntry", false);
        return receivedEntry(receiver, receiver.higherEntry(key));
    }

    /**
     * Weaves {@code NavigableMap.pollFirstEntry}, a removal (#1294).
     *
     * @param receiver the map
     * @return the entry removed, or null
     */
    public static Map.@Nullable Entry<Object, Object> navigablePollFirstEntry(NavigableMap<Object, Object> receiver) {
        ControlledSchedule.point();
        record(receiver, "pollFirstEntry", true);
        return receivedEntry(receiver, receiver.pollFirstEntry());
    }

    /**
     * Weaves {@code NavigableMap.pollLastEntry}, a removal (#1294).
     *
     * @param receiver the map
     * @return the entry removed, or null
     */
    public static Map.@Nullable Entry<Object, Object> navigablePollLastEntry(NavigableMap<Object, Object> receiver) {
        ControlledSchedule.point();
        record(receiver, "pollLastEntry", true);
        return receivedEntry(receiver, receiver.pollLastEntry());
    }

    /**
     * Weaves {@code Map.forEach}: over a map that orders what passes through it, each key and
     * value is received before the action sees it (#1294).
     *
     * @param receiver the map
     * @param action   the action to run on each entry
     */
    public static void mapForEach(Map<Object, Object> receiver,
                                  java.util.function.BiConsumer<Object, Object> action) {
        ControlledSchedule.point();
        record(receiver, "forEach", false);
        MapWalkHooks.walked(receiver, null);
        if (action == null || !handsOver(receiver)) {
            receiver.forEach(action);
            return;
        }
        receiver.forEach((key, value) -> {
            received(receiver, key);
            received(receiver, value);
            action.accept(key, value);
        });
    }

    /**
     * Weaves {@code Map.getOrDefault}, a read like {@code get} (#1294).
     *
     * @param receiver     the map
     * @param key          the key looked up
     * @param defaultValue what to return for an absent key
     * @return the mapped value, or {@code defaultValue}
     */
    @SuppressWarnings("ReferenceEquality") // the default came back, or a mapped value did
    public static @Nullable Object mapGetOrDefault(Map<Object, Object> receiver, Object key,
                                                   Object defaultValue) {
        ControlledSchedule.point();
        Perturbation.key(receiver, key, false); // a check-then-act on the key is a window (#2072)
        record(receiver, "getOrDefault", false);
        Object value = receiver.getOrDefault(key, defaultValue);
        if (value != defaultValue) { // NOPMD CompareObjectsWithEquals - the same object, not an equal one
            missSettled(receiver, key);
        } // the default back may be a miss, or that very value mapped: it says nothing (#1945)
        return value == defaultValue ? value : received(receiver, value); // NOPMD CompareObjectsWithEquals - the same object, not an equal one
    }

    /**
     * Weaves {@code Map.putIfAbsent}: the value and the key are published before the call, as by
     * {@link #mapPut}, and the value's release is withdrawn when the key was taken; the value
     * already there is received (#1294).
     *
     * @param receiver the map
     * @param key      the key the value is stored under when absent
     * @param value    the value to store for an absent key
     * @return the value already mapped, or {@code null} when this one went in
     */
    public static @Nullable Object mapPutIfAbsent(Map<Object, Object> receiver, Object key,
                                                  Object value) {
        ControlledSchedule.point();
        Perturbation.key(receiver, key, true); // a check-then-act on the key is a window (#2072)
        record(receiver, "putIfAbsent", true);
        // The key first: retract withdraws only this thread's last release, which must be the
        // value's. A refused key's release stays, and orders nothing it should not: the map holds
        // either an equal object this call never touched or this same one, published by its put.
        // The slot first of all: a refused key stored nothing, so its slot release is withdrawn.
        HappensBefore.@Nullable Withdrawable slot = publishingSlot(receiver, key);
        publishingKey(receiver, key);
        boolean published = publishing(receiver, value);
        storingGuarded(receiver, value);
        boolean stored = false;
        try {
            NonAtomicConcurrentMapUpdateDetector claims = claimsFor(receiver);
            int round = claims != null ? claims.claimRound() : 0;
            long before = invalidationsSoFar();
            Object walks = MapWalkHooks.underWay(receiver);
            Object present = receiver.putIfAbsent(key, value);
            stored = present == null;
            if (stored && claims != null) {
                claims.agentClaim(receiver, key, false, round);
            }
            if (stored) {
                MapWalkHooks.keyPassed(receiver, key); // a key that is there is found without its lock
                storedFuture(receiver, key, value);
                MapWalkHooks.added(walks, receiver, key);
            } else {
                droppedFuture(present, value);
            }
            putIfAbsentHalf(receiver, key, value, present, before);
            valueSeen(receiver, key, stored ? value : present);
            return received(receiver, present);
        } finally {
            if (!stored) {
                HappensBefore.withdraw(slot);
            }
            if (published && !stored) {
                HappensBefore.retract(value);
            }
        }
    }

    /**
     * Weaves {@code Deque.peekFirst}, a read of the head (#1294).
     *
     * @param receiver the deque
     * @return the first element, or null
     */
    public static @Nullable Object dequePeekFirst(Deque<Object> receiver) {
        ControlledSchedule.point();
        record(receiver, "peekFirst", false);
        return received(receiver, receiver.peekFirst());
    }

    /**
     * Weaves {@code Deque.peekLast}, a read of the tail (#1294).
     *
     * @param receiver the deque
     * @return the last element, or null
     */
    public static @Nullable Object dequePeekLast(Deque<Object> receiver) {
        ControlledSchedule.point();
        record(receiver, "peekLast", false);
        return received(receiver, receiver.peekLast());
    }

    /**
     * Weaves {@code Vector.elementAt}, a read of one element (#1294).
     *
     * @param receiver the vector
     * @param index the position read, handed on unchanged, so one out of range throws as the original call does
     * @return the element
     */
    public static @Nullable Object vectorElementAt(java.util.Vector<Object> receiver, int index) { // NOPMD LooseCoupling - the hook takes the class that declares the call
        ControlledSchedule.point();
        record(receiver, "elementAt", false);
        return received(receiver, receiver.elementAt(index));
    }

    /**
     * Weaves {@code Vector.firstElement}, a read of the first element (#1294).
     *
     * @param receiver the vector
     * @return the first element
     */
    public static @Nullable Object vectorFirstElement(java.util.Vector<Object> receiver) { // NOPMD LooseCoupling - the hook takes the class that declares the call
        ControlledSchedule.point();
        record(receiver, "firstElement", false);
        return received(receiver, receiver.firstElement());
    }

    /**
     * Weaves {@code Vector.lastElement}, a read of the last element (#1294).
     *
     * @param receiver the vector
     * @return the last element
     */
    public static @Nullable Object vectorLastElement(java.util.Vector<Object> receiver) { // NOPMD LooseCoupling - the hook takes the class that declares the call
        ControlledSchedule.point();
        record(receiver, "lastElement", false);
        return received(receiver, receiver.lastElement());
    }

    /**
     * Weaves {@code Stack.peek}, a read of the top (#1294).
     *
     * @param receiver the stack
     * @return the top element
     */
    public static @Nullable Object stackPeek(java.util.Stack<Object> receiver) { // NOPMD LooseCoupling - the hook takes the class that declares the call
        ControlledSchedule.point();
        record(receiver, "peek", false);
        return received(receiver, receiver.peek());
    }

    /**
     * Weaves {@code Stack.pop}, which takes the top (#1294).
     *
     * @param receiver the stack
     * @return the element taken
     */
    public static @Nullable Object stackPop(java.util.Stack<Object> receiver) { // NOPMD LooseCoupling - the hook takes the class that declares the call
        ControlledSchedule.point();
        record(receiver, "pop", true);
        return received(receiver, receiver.pop());
    }

    /**
     * Weaves {@code Deque.getFirst}, a read of the head that throws when there is none (#1294).
     *
     * @param receiver the deque
     * @return the first element
     */
    public static @Nullable Object dequeGetFirst(Deque<Object> receiver) {
        ControlledSchedule.point();
        record(receiver, "getFirst", false);
        return received(receiver, receiver.getFirst());
    }

    /**
     * Weaves {@code Deque.getLast}, a read of the tail that throws when there is none (#1294).
     *
     * @param receiver the deque
     * @return the last element
     */
    public static @Nullable Object dequeGetLast(Deque<Object> receiver) {
        ControlledSchedule.point();
        record(receiver, "getLast", false);
        return received(receiver, receiver.getLast());
    }

    /**
     * Weaves {@code List.getFirst}, a read of the first element (#1294).
     *
     * @param receiver the list
     * @return the first element
     */
    public static @Nullable Object listGetFirst(List<Object> receiver) {
        ControlledSchedule.point();
        record(receiver, "getFirst", false);
        return received(receiver, receiver.getFirst());
    }

    /**
     * Weaves {@code List.getLast}, a read of the last element (#1294).
     *
     * @param receiver the list
     * @return the last element
     */
    public static @Nullable Object listGetLast(List<Object> receiver) {
        ControlledSchedule.point();
        record(receiver, "getLast", false);
        return received(receiver, receiver.getLast());
    }

    /**
     * Weaves {@code SortedSet.first}, a read of the lowest element (#1294).
     *
     * @param receiver the set
     * @return the lowest element
     */
    public static @Nullable Object sortedSetFirst(java.util.SortedSet<Object> receiver) {
        ControlledSchedule.point();
        record(receiver, "first", false);
        return received(receiver, receiver.first());
    }

    /**
     * Weaves {@code SortedSet.last}, a read of the highest element (#1294).
     *
     * @param receiver the set
     * @return the highest element
     */
    public static @Nullable Object sortedSetLast(java.util.SortedSet<Object> receiver) {
        ControlledSchedule.point();
        record(receiver, "last", false);
        return received(receiver, receiver.last());
    }

    /**
     * Weaves {@code NavigableSet.floor}, a read of one element (#1294).
     *
     * @param receiver the set
     * @param bound the element compared against
     * @return the element found, or null
     */
    public static @Nullable Object navigableSetFloor(java.util.NavigableSet<Object> receiver, Object bound) {
        ControlledSchedule.point();
        record(receiver, "floor", false);
        return received(receiver, receiver.floor(bound));
    }

    /**
     * Weaves {@code NavigableSet.ceiling}, a read of one element (#1294).
     *
     * @param receiver the set
     * @param bound the element compared against
     * @return the element found, or null
     */
    public static @Nullable Object navigableSetCeiling(java.util.NavigableSet<Object> receiver, Object bound) {
        ControlledSchedule.point();
        record(receiver, "ceiling", false);
        return received(receiver, receiver.ceiling(bound));
    }

    /**
     * Weaves {@code NavigableSet.lower}, a read of one element (#1294).
     *
     * @param receiver the set
     * @param bound the element compared against
     * @return the element found, or null
     */
    public static @Nullable Object navigableSetLower(java.util.NavigableSet<Object> receiver, Object bound) {
        ControlledSchedule.point();
        record(receiver, "lower", false);
        return received(receiver, receiver.lower(bound));
    }

    /**
     * Weaves {@code NavigableSet.higher}, a read of one element (#1294).
     *
     * @param receiver the set
     * @param bound the element compared against
     * @return the element found, or null
     */
    public static @Nullable Object navigableSetHigher(java.util.NavigableSet<Object> receiver, Object bound) {
        ControlledSchedule.point();
        record(receiver, "higher", false);
        return received(receiver, receiver.higher(bound));
    }

    /**
     * Weaves {@code NavigableSet.pollFirst}, which takes the lowest element (#1294).
     *
     * @param receiver the set
     * @return the element taken, or null
     */
    public static @Nullable Object navigableSetPollFirst(java.util.NavigableSet<Object> receiver) {
        ControlledSchedule.point();
        record(receiver, "pollFirst", true);
        return received(receiver, receiver.pollFirst());
    }

    /**
     * Weaves {@code NavigableSet.pollLast}, which takes the highest element (#1294).
     *
     * @param receiver the set
     * @return the element taken, or null
     */
    public static @Nullable Object navigableSetPollLast(java.util.NavigableSet<Object> receiver) {
        ControlledSchedule.point();
        record(receiver, "pollLast", true);
        return received(receiver, receiver.pollLast());
    }

    /**
     * Weaves {@code Stack.push}: a stack is a synchronized collection, so the push publishes the
     * element to whoever later reads it, as an add does (#1294).
     *
     * @param receiver the stack
     * @param element  what goes on top, released before the push when it is not null
     * @return the element, as the call it replaced returns
     */
    public static @Nullable Object stackPush(java.util.Stack<Object> receiver, Object element) { // NOPMD LooseCoupling - the hook takes the class that declares the call
        ControlledSchedule.point();
        record(receiver, "push", true);
        publishing(receiver, element);
        elementAdding(receiver, element); // a stack held as a map's value (#2102)
        return receiver.push(element);
    }

    /**
     * Weaves {@code Deque.descendingIterator()}, the walk from the tail: each element is received
     * as the loop reaches it, as {@link #iterableIterator} does for the walk from the head (#1294).
     *
     * @param receiver the deque
     * @return its descending iterator
     */
    public static Iterator<Object> dequeDescendingIterator(Deque<Object> receiver) {
        ControlledSchedule.point();
        iterated(receiver, false);
        return ReceivingIterators.receivingIterator(receiver, receiver.descendingIterator());
    }

    /**
     * Weaves {@code Collection.parallelStream()}, as {@link #collectionStream}: each element is
     * received on the thread whose part of the pipeline reaches it (#1294).
     *
     * @param receiver the collection
     * @return its parallel stream
     */
    public static java.util.stream.Stream<Object> collectionParallelStream(Collection<Object> receiver) {
        ControlledSchedule.point();
        iterated(receiver, false);
        return ReceivingIterators.receivingStream(receiver, receiver.parallelStream());
    }

    /**
     * Weaves {@code List.listIterator()}, a walk of the list in either direction: each element is
     * received as {@code next} or {@code previous} hands it out, as {@link #iterableIterator} does
     * (#1294).
     *
     * @param receiver the list
     * @return its list iterator
     */
    public static java.util.ListIterator<Object> listListIterator(List<Object> receiver) {
        ControlledSchedule.point();
        iterated(receiver, false);
        return receivingListIterator(receiver, receiver.listIterator());
    }

    /**
     * Weaves {@code List.listIterator(int)}, as {@link #listListIterator(List)} from {@code index}.
     *
     * @param receiver the list
     * @param index    the position the walk starts at
     * @return its list iterator
     */
    public static java.util.ListIterator<Object> listListIterator(List<Object> receiver, int index) {
        ControlledSchedule.point();
        iterated(receiver, false);
        return receivingListIterator(receiver, receiver.listIterator(index));
    }

    private static java.util.ListIterator<Object> receivingListIterator(List<Object> receiver,
            java.util.ListIterator<Object> elements) {
        Consumer<Object> receiving = elements == null ? null : ReceivingIterators.receiving(receiver);
        return receiving == null ? elements : new ReceivingIterators.ReceivingListIterator(receiver, elements, receiving);
    }

    /**
     * Weaves {@code ConcurrentHashMap.elements()}, the legacy walk of the values: each value is
     * received as {@code nextElement} hands it out (#1294).
     *
     * @param receiver the map
     * @return its values, one at a time
     */
    // Substitutes ConcurrentHashMap.elements(), so it must make that call and return its Enumeration.
    @SuppressWarnings("JdkObsolete")
    public static java.util.Enumeration<Object> concurrentMapElements(
            java.util.concurrent.ConcurrentHashMap<Object, Object> receiver) { // NOPMD LooseCoupling - elements() is declared by ConcurrentHashMap
        ControlledSchedule.point();
        record(receiver, "elements", false);
        return receivingEnumeration(receiver, receiver.elements());
    }

    /**
     * Weaves {@code Hashtable.elements()}, as {@link #concurrentMapElements} (#1294).
     *
     * @param receiver the table
     * @return its values, one at a time
     */
    public static java.util.Enumeration<Object> hashtableElements(java.util.Hashtable<Object, Object> receiver) { // NOPMD LooseCoupling - elements() is declared by Hashtable
        ControlledSchedule.point();
        record(receiver, "elements", false);
        return receivingEnumeration(receiver, receiver.elements());
    }

    /**
     * Weaves {@code ConcurrentHashMap.keys()}, the legacy walk of the keys: each key is received
     * as {@code nextElement} hands it out, since a put publishes its key too (#1294).
     *
     * @param receiver the map
     * @return its keys, one at a time
     */
    // Substitutes ConcurrentHashMap.keys(), so it must make that call and return its Enumeration.
    @SuppressWarnings("JdkObsolete")
    public static java.util.Enumeration<Object> concurrentMapKeys(
            java.util.concurrent.ConcurrentHashMap<Object, Object> receiver) { // NOPMD LooseCoupling - keys() is declared by ConcurrentHashMap
        ControlledSchedule.point();
        record(receiver, "keys", false);
        return receivingEnumeration(receiver, receiver.keys());
    }

    /**
     * Weaves {@code Hashtable.keys()}, as {@link #concurrentMapKeys} (#1294).
     *
     * @param receiver the table
     * @return its keys, one at a time
     */
    public static java.util.Enumeration<Object> hashtableKeys(java.util.Hashtable<Object, Object> receiver) { // NOPMD LooseCoupling - keys() is declared by Hashtable
        ControlledSchedule.point();
        record(receiver, "keys", false);
        return receivingEnumeration(receiver, receiver.keys());
    }

    // Wraps the Enumeration the substituted call returned, so it must be one.
    @SuppressWarnings("JdkObsolete")
    private static java.util.Enumeration<Object> receivingEnumeration(Object receiver,
            java.util.Enumeration<Object> elements) {
        if (elements == null || !HappensBefore.publishesElements(receiver)) {
            return elements;
        }
        return new java.util.Enumeration<>() {
            @Override
            public boolean hasMoreElements() {
                return elements.hasMoreElements();
            }

            @Override
            public @Nullable Object nextElement() {
                Object element = elements.nextElement();
                receive(element);
                return element;
            }
        };
    }

    /**
     * Weaves {@code ConcurrentHashMap.search(long, BiFunction)}: what the search returns, most
     * often the value it stopped at, is received by the caller (#1294).
     *
     * @param receiver             the map
     * @param parallelismThreshold the size from which the map splits the search across the pool
     * @param searchFunction       the function that returns non-null for a match
     * @return the first non-null result, or null
     */
    public static @Nullable Object concurrentMapSearch(
            java.util.concurrent.ConcurrentHashMap<Object, Object> receiver, long parallelismThreshold, // NOPMD LooseCoupling - search is declared by ConcurrentHashMap
            BiFunction<Object, Object, Object> searchFunction) {
        ControlledSchedule.point();
        record(receiver, "search", false);
        return received(receiver, receiver.search(parallelismThreshold, searchFunction));
    }

    /**
     * Weaves {@code ConcurrentHashMap.reduceValues(long, BiFunction)}: the reduction, one of the
     * values when the reducer picks rather than combines, is received by the caller (#1294).
     *
     * @param receiver             the map
     * @param parallelismThreshold the size from which the map splits the work across the pool
     * @param reducer              the function combining two values
     * @return the reduction, or null when the map is empty
     */
    public static @Nullable Object concurrentMapReduceValues(
            java.util.concurrent.ConcurrentHashMap<Object, Object> receiver, long parallelismThreshold, // NOPMD LooseCoupling - reduceValues is declared by ConcurrentHashMap
            BiFunction<Object, Object, Object> reducer) {
        ControlledSchedule.point();
        record(receiver, "reduceValues", false);
        return received(receiver, receiver.reduceValues(parallelismThreshold, reducer));
    }

    /**
     * Weaves {@code ConcurrentHashMap.reduceValues(long, Function, BiFunction)}, as
     * {@link #concurrentMapReduceValues(java.util.concurrent.ConcurrentHashMap, long, BiFunction)}
     * on what the transformer made of each value.
     *
     * @param receiver             the map
     * @param parallelismThreshold the size from which the map splits the work across the pool
     * @param transformer          the function applied to each value first, null to skip one
     * @param reducer              the function combining two transformed values
     * @return the reduction, or null when nothing was left to reduce
     */
    public static @Nullable Object concurrentMapReduceValues(
            java.util.concurrent.ConcurrentHashMap<Object, Object> receiver, long parallelismThreshold, // NOPMD LooseCoupling - reduceValues is declared by ConcurrentHashMap
            Function<Object, Object> transformer, BiFunction<Object, Object, Object> reducer) {
        ControlledSchedule.point();
        record(receiver, "reduceValues", false);
        return received(receiver, receiver.reduceValues(parallelismThreshold, transformer, reducer));
    }

    /**
     * Weaves {@code ConcurrentHashMap.searchValues(long, Function)}: what the search returns, most
     * often one of the values, is received by the caller, as {@link #concurrentMapSearch} (#1375).
     *
     * @param receiver             the map
     * @param parallelismThreshold the size from which the map splits the search across the pool
     * @param searchFunction       the function that returns non-null for a match
     * @return the first non-null result, or null
     * @since 1.14.4
     */
    public static @Nullable Object concurrentMapSearchValues(
            java.util.concurrent.ConcurrentHashMap<Object, Object> receiver, long parallelismThreshold, // NOPMD LooseCoupling - searchValues is declared by ConcurrentHashMap
            Function<Object, Object> searchFunction) {
        ControlledSchedule.point();
        record(receiver, "searchValues", false);
        return received(receiver, receiver.searchValues(parallelismThreshold, searchFunction));
    }

    /**
     * Weaves {@code ConcurrentHashMap.searchKeys(long, Function)}, as {@link #concurrentMapSearchValues}:
     * a key the map published is received (#1375).
     *
     * @param receiver             the map
     * @param parallelismThreshold the size from which the map splits the search across the pool
     * @param searchFunction       the function that returns non-null for a match
     * @return the first non-null result, or null
     * @since 1.14.4
     */
    public static @Nullable Object concurrentMapSearchKeys(
            java.util.concurrent.ConcurrentHashMap<Object, Object> receiver, long parallelismThreshold, // NOPMD LooseCoupling - searchKeys is declared by ConcurrentHashMap
            Function<Object, Object> searchFunction) {
        ControlledSchedule.point();
        record(receiver, "searchKeys", false);
        return received(receiver, receiver.searchKeys(parallelismThreshold, searchFunction));
    }

    /**
     * Weaves {@code ConcurrentHashMap.searchEntries(long, Function)}, as
     * {@link #concurrentMapSearchValues} (#1375).
     *
     * @param receiver             the map
     * @param parallelismThreshold the size from which the map splits the search across the pool
     * @param searchFunction       the function that returns non-null for a match
     * @return the first non-null result, or null
     * @since 1.14.4
     */
    public static @Nullable Object concurrentMapSearchEntries(
            java.util.concurrent.ConcurrentHashMap<Object, Object> receiver, long parallelismThreshold, // NOPMD LooseCoupling - searchEntries is declared by ConcurrentHashMap
            Function<Map.Entry<Object, Object>, Object> searchFunction) {
        ControlledSchedule.point();
        record(receiver, "searchEntries", false);
        return received(receiver, receiver.searchEntries(parallelismThreshold, searchFunction));
    }

    /**
     * Weaves {@code ConcurrentHashMap.reduce(long, BiFunction, BiFunction)}: the reduction is
     * received, as {@link #concurrentMapReduceValues} (#1375).
     *
     * @param receiver             the map
     * @param parallelismThreshold the size from which the map splits the work across the pool
     * @param transformer          what each key and value become
     * @param reducer              the function combining two transformed results
     * @return the reduction, or null when nothing was transformed
     * @since 1.14.4
     */
    public static @Nullable Object concurrentMapReduce(
            java.util.concurrent.ConcurrentHashMap<Object, Object> receiver, long parallelismThreshold, // NOPMD LooseCoupling - reduce is declared by ConcurrentHashMap
            BiFunction<Object, Object, Object> transformer, BiFunction<Object, Object, Object> reducer) {
        ControlledSchedule.point();
        record(receiver, "reduce", false);
        return received(receiver, receiver.reduce(parallelismThreshold, transformer, reducer));
    }

    /**
     * Weaves {@code ConcurrentHashMap.reduceKeys(long, BiFunction)}: the reduction, one of the
     * keys when the reducer picks, is received (#1375).
     *
     * @param receiver             the map
     * @param parallelismThreshold the size from which the map splits the work across the pool
     * @param reducer              the function combining two keys
     * @return the reduction, or null when the map is empty
     * @since 1.14.4
     */
    public static @Nullable Object concurrentMapReduceKeys(
            java.util.concurrent.ConcurrentHashMap<Object, Object> receiver, long parallelismThreshold, // NOPMD LooseCoupling - reduceKeys is declared by ConcurrentHashMap
            BiFunction<Object, Object, Object> reducer) {
        ControlledSchedule.point();
        record(receiver, "reduceKeys", false);
        return received(receiver, receiver.reduceKeys(parallelismThreshold, reducer));
    }

    /**
     * Weaves {@code ConcurrentHashMap.reduceKeys(long, Function, BiFunction)}, as
     * {@link #concurrentMapReduceKeys(java.util.concurrent.ConcurrentHashMap, long, BiFunction)} (#1375).
     *
     * @param receiver             the map
     * @param parallelismThreshold the size from which the map splits the work across the pool
     * @param transformer          what each key becomes
     * @param reducer              the function combining two transformed keys
     * @return the reduction, or null when nothing was transformed
     * @since 1.14.4
     */
    public static @Nullable Object concurrentMapReduceKeys(
            java.util.concurrent.ConcurrentHashMap<Object, Object> receiver, long parallelismThreshold, // NOPMD LooseCoupling - reduceKeys is declared by ConcurrentHashMap
            Function<Object, Object> transformer, BiFunction<Object, Object, Object> reducer) {
        ControlledSchedule.point();
        record(receiver, "reduceKeys", false);
        return received(receiver, receiver.reduceKeys(parallelismThreshold, transformer, reducer));
    }

    /**
     * Weaves {@code ConcurrentHashMap.reduceEntries(long, BiFunction)}: the reduction is one of
     * the map's entries, so its key and value, which the map published, are received (#1375).
     *
     * @param receiver             the map
     * @param parallelismThreshold the size from which the map splits the work across the pool
     * @param reducer              the function combining two entries
     * @return the reduction, or null when the map is empty
     * @since 1.14.4
     */
    public static Map.@Nullable Entry<Object, Object> concurrentMapReduceEntries(
            java.util.concurrent.ConcurrentHashMap<Object, Object> receiver, long parallelismThreshold, // NOPMD LooseCoupling - reduceEntries is declared by ConcurrentHashMap
            BiFunction<Map.Entry<Object, Object>, Map.Entry<Object, Object>, ? extends Map.Entry<Object, Object>> reducer) {
        ControlledSchedule.point();
        record(receiver, "reduceEntries", false);
        Map.Entry<Object, Object> entry = receiver.reduceEntries(parallelismThreshold, reducer);
        if (entry != null) {
            received(receiver, entry.getKey());
            received(receiver, entry.getValue());
        }
        return entry;
    }

    /**
     * Weaves {@code ConcurrentHashMap.reduceEntries(long, Function, BiFunction)}: the reduction is
     * received, as {@link #concurrentMapReduceValues} (#1375).
     *
     * @param receiver             the map
     * @param parallelismThreshold the size from which the map splits the work across the pool
     * @param transformer          what each entry becomes
     * @param reducer              the function combining two transformed entries
     * @return the reduction, or null when nothing was transformed
     * @since 1.14.4
     */
    public static @Nullable Object concurrentMapReduceEntries(
            java.util.concurrent.ConcurrentHashMap<Object, Object> receiver, long parallelismThreshold, // NOPMD LooseCoupling - reduceEntries is declared by ConcurrentHashMap
            Function<Map.Entry<Object, Object>, Object> transformer, BiFunction<Object, Object, Object> reducer) {
        ControlledSchedule.point();
        record(receiver, "reduceEntries", false);
        return received(receiver, receiver.reduceEntries(parallelismThreshold, transformer, reducer));
    }

    /**
     * Weaves {@code Collection.toArray()}, which hands out every element at once: all of them are
     * received by the caller (#1294).
     *
     * @param receiver the collection
     * @return its elements
     */
    public static Object[] collectionToArray(Collection<Object> receiver) {
        ControlledSchedule.point();
        iterated(receiver, true);
        return ReceivingIterators.handedOut(receiver, receiver.toArray(), false);
    }

    /**
     * Weaves {@code Collection.toArray(T[])}, as {@link #collectionToArray(Collection)}. When the
     * collection filled the array it was given, receiving stops at the null it wrote after its
     * last element, so what the caller had left further on in the array is not received.
     *
     * @param receiver the collection
     * @param into     the array to fill when it is long enough
     * @return the array holding the elements
     */
    @SuppressWarnings("ReferenceEquality") // the array handed in, or another
    public static Object[] collectionToArray(Collection<Object> receiver, Object[] into) {
        ControlledSchedule.point();
        iterated(receiver, true);
        Object[] elements = receiver.toArray(into);
        return ReceivingIterators.handedOut(receiver, elements, elements == into); // NOPMD CompareObjectsWithEquals - identity is the point
    }

    /**
     * Weaves {@code Collection.toArray(IntFunction)}, as {@link #collectionToArray(Collection)}.
     *
     * @param receiver  the collection
     * @param generator makes the array the elements go into, as the call it replaced uses it
     * @return a new array holding the elements
     */
    public static Object[] collectionToArray(Collection<Object> receiver,
                                             java.util.function.IntFunction<Object[]> generator) {
        ControlledSchedule.point();
        iterated(receiver, true);
        return ReceivingIterators.handedOut(receiver, receiver.toArray(generator), false);
    }

    /**
     * Weaves {@code BitSet.set(int)}, a write to the shared words (#1297).
     *
     * @param receiver the bit set the call was made on
     * @param bitIndex the index of the bit
     */
    public static void bitSetSet(BitSet receiver, int bitIndex) {
        ControlledSchedule.point();
        record(receiver, "set", true);
        receiver.set(bitIndex);
    }

    /**
     * Weaves {@code BitSet.set(int, boolean)}, a write to the shared words (#1297).
     *
     * @param receiver the bit set the call was made on
     * @param bitIndex the index of the bit
     * @param value what the bit or range is set to
     */
    public static void bitSetSet(BitSet receiver, int bitIndex, boolean value) {
        ControlledSchedule.point();
        record(receiver, "set", true);
        receiver.set(bitIndex, value);
    }

    /**
     * Weaves {@code BitSet.set(int, int)}, a write to the shared words (#1297).
     *
     * @param receiver the bit set the call was made on
     * @param fromIndex the first index of the range, inclusive
     * @param toIndex the end of the range, exclusive
     */
    public static void bitSetSet(BitSet receiver, int fromIndex, int toIndex) {
        ControlledSchedule.point();
        record(receiver, "set", true);
        receiver.set(fromIndex, toIndex);
    }

    /**
     * Weaves {@code BitSet.set(int, int, boolean)}, a write to the shared words (#1297).
     *
     * @param receiver the bit set the call was made on
     * @param fromIndex the first index of the range, inclusive
     * @param toIndex the end of the range, exclusive
     * @param value what the bit or range is set to
     */
    public static void bitSetSet(BitSet receiver, int fromIndex, int toIndex, boolean value) {
        ControlledSchedule.point();
        record(receiver, "set", true);
        receiver.set(fromIndex, toIndex, value);
    }

    /**
     * Weaves {@code BitSet.clear(int)}, a write to the shared words (#1297).
     *
     * @param receiver the bit set the call was made on
     * @param bitIndex the index of the bit
     */
    public static void bitSetClear(BitSet receiver, int bitIndex) {
        ControlledSchedule.point();
        record(receiver, "clear", true);
        receiver.clear(bitIndex);
    }

    /**
     * Weaves {@code BitSet.clear(int, int)}, a write to the shared words (#1297).
     *
     * @param receiver the bit set the call was made on
     * @param fromIndex the first index of the range, inclusive
     * @param toIndex the end of the range, exclusive
     */
    public static void bitSetClear(BitSet receiver, int fromIndex, int toIndex) {
        ControlledSchedule.point();
        record(receiver, "clear", true);
        receiver.clear(fromIndex, toIndex);
    }

    /**
     * Weaves {@code BitSet.clear()}, a write to the shared words (#1297).
     *
     * @param receiver the bit set the call was made on
     */
    public static void bitSetClear(BitSet receiver) {
        ControlledSchedule.point();
        record(receiver, "clear", true);
        receiver.clear();
    }

    /**
     * Weaves {@code BitSet.flip(int)}, a write to the shared words (#1297).
     *
     * @param receiver the bit set the call was made on
     * @param bitIndex the index of the bit
     */
    public static void bitSetFlip(BitSet receiver, int bitIndex) {
        ControlledSchedule.point();
        record(receiver, "flip", true);
        receiver.flip(bitIndex);
    }

    /**
     * Weaves {@code BitSet.flip(int, int)}, a write to the shared words (#1297).
     *
     * @param receiver the bit set the call was made on
     * @param fromIndex the first index of the range, inclusive
     * @param toIndex the end of the range, exclusive
     */
    public static void bitSetFlip(BitSet receiver, int fromIndex, int toIndex) {
        ControlledSchedule.point();
        record(receiver, "flip", true);
        receiver.flip(fromIndex, toIndex);
    }

    /**
     * Weaves {@code BitSet.and(BitSet)}, a write to the shared words (#1297).
     *
     * @param receiver the bit set the call was made on
     * @param other the bit set combined into the receiver, which is only read
     */
    public static void bitSetAnd(BitSet receiver, BitSet other) {
        ControlledSchedule.point();
        record(receiver, "and", true);
        record(other, "and", false);
        receiver.and(other);
    }

    /**
     * Weaves {@code BitSet.or(BitSet)}, a write to the shared words (#1297).
     *
     * @param receiver the bit set the call was made on
     * @param other the bit set combined into the receiver, which is only read
     */
    public static void bitSetOr(BitSet receiver, BitSet other) {
        ControlledSchedule.point();
        record(receiver, "or", true);
        record(other, "or", false);
        receiver.or(other);
    }

    /**
     * Weaves {@code BitSet.xor(BitSet)}, a write to the shared words (#1297).
     *
     * @param receiver the bit set the call was made on
     * @param other the bit set combined into the receiver, which is only read
     */
    public static void bitSetXor(BitSet receiver, BitSet other) {
        ControlledSchedule.point();
        record(receiver, "xor", true);
        record(other, "xor", false);
        receiver.xor(other);
    }

    /**
     * Weaves {@code BitSet.andNot(BitSet)}, a write to the shared words (#1297).
     *
     * @param receiver the bit set the call was made on
     * @param other the bit set combined into the receiver, which is only read
     */
    public static void bitSetAndNot(BitSet receiver, BitSet other) {
        ControlledSchedule.point();
        record(receiver, "andNot", true);
        record(other, "andNot", false);
        receiver.andNot(other);
    }

    /**
     * Weaves {@code BitSet.get(int)}, a read of the shared words (#1297).
     *
     * @param receiver the bit set the call was made on
     * @param bitIndex the index of the bit
     * @return what the call it replaced returns
     */
    public static boolean bitSetGet(BitSet receiver, int bitIndex) {
        ControlledSchedule.point();
        record(receiver, "get", false);
        return receiver.get(bitIndex);
    }

    /**
     * Weaves {@code BitSet.get(int, int)}, a read of the shared words (#1297).
     *
     * @param receiver the bit set the call was made on
     * @param fromIndex the first index of the range, inclusive
     * @param toIndex the end of the range, exclusive
     * @return what the call it replaced returns
     */
    public static BitSet bitSetGet(BitSet receiver, int fromIndex, int toIndex) {
        ControlledSchedule.point();
        record(receiver, "get", false);
        return receiver.get(fromIndex, toIndex);
    }

    /**
     * Weaves {@code BitSet.cardinality()}, a read of the shared words (#1297).
     *
     * @param receiver the bit set the call was made on
     * @return what the call it replaced returns
     */
    public static int bitSetCardinality(BitSet receiver) {
        ControlledSchedule.point();
        record(receiver, "cardinality", false);
        return receiver.cardinality();
    }

    /**
     * Weaves {@code BitSet.nextSetBit(int)}, a read of the shared words (#1297).
     *
     * @param receiver the bit set the call was made on
     * @param fromIndex the index the search starts at, inclusive
     * @return what the call it replaced returns
     */
    public static int bitSetNextSetBit(BitSet receiver, int fromIndex) {
        ControlledSchedule.point();
        record(receiver, "nextSetBit", false);
        return receiver.nextSetBit(fromIndex);
    }

    /**
     * Weaves {@code BitSet.nextClearBit(int)}, a read of the shared words (#1297).
     *
     * @param receiver the bit set the call was made on
     * @param fromIndex the index the search starts at, inclusive
     * @return what the call it replaced returns
     */
    public static int bitSetNextClearBit(BitSet receiver, int fromIndex) {
        ControlledSchedule.point();
        record(receiver, "nextClearBit", false);
        return receiver.nextClearBit(fromIndex);
    }

    /**
     * Weaves {@code BitSet.length()}, a read of the shared words (#1297).
     *
     * @param receiver the bit set the call was made on
     * @return what the call it replaced returns
     */
    public static int bitSetLength(BitSet receiver) {
        ControlledSchedule.point();
        record(receiver, "length", false);
        return receiver.length();
    }

    /**
     * Weaves {@code BitSet.isEmpty()}, a read of the shared words (#1297).
     *
     * @param receiver the bit set the call was made on
     * @return what the call it replaced returns
     */
    public static boolean bitSetIsEmpty(BitSet receiver) {
        ControlledSchedule.point();
        record(receiver, "isEmpty", false);
        return receiver.isEmpty();
    }

    /**
     * Weaves {@code BitSet.previousSetBit(int)}, a read of the shared words (#1306).
     *
     * @param receiver the bit set the call was made on
     * @param fromIndex the index the search starts at, inclusive
     * @return what the call it replaced returns
     */
    public static int bitSetPreviousSetBit(BitSet receiver, int fromIndex) {
        ControlledSchedule.point();
        record(receiver, "previousSetBit", false);
        return receiver.previousSetBit(fromIndex);
    }

    /**
     * Weaves {@code BitSet.previousClearBit(int)}, a read of the shared words (#1306).
     *
     * @param receiver the bit set the call was made on
     * @param fromIndex the index the search starts at, inclusive
     * @return what the call it replaced returns
     */
    public static int bitSetPreviousClearBit(BitSet receiver, int fromIndex) {
        ControlledSchedule.point();
        record(receiver, "previousClearBit", false);
        return receiver.previousClearBit(fromIndex);
    }

    /**
     * Weaves {@code BitSet.intersects(BitSet)}, a read of the shared words (#1306).
     *
     * @param receiver the bit set the call was made on
     * @param other the bit set compared with the receiver, which is only read
     * @return what the call it replaced returns
     */
    public static boolean bitSetIntersects(BitSet receiver, BitSet other) {
        ControlledSchedule.point();
        record(receiver, "intersects", false);
        record(other, "intersects", false);
        return receiver.intersects(other);
    }

    /**
     * Weaves {@code BitSet.size()}, a read of the shared words (#1306).
     *
     * @param receiver the bit set the call was made on
     * @return what the call it replaced returns
     */
    public static int bitSetSize(BitSet receiver) {
        ControlledSchedule.point();
        record(receiver, "size", false);
        return receiver.size();
    }

    /**
     * Weaves {@code BitSet.stream()}, a read of the shared words (#1306).
     *
     * @param receiver the bit set the call was made on
     * @return what the call it replaced returns
     */
    public static java.util.stream.IntStream bitSetStream(BitSet receiver) {
        ControlledSchedule.point();
        record(receiver, "stream", false);
        return receiver.stream();
    }

    /**
     * Weaves {@code BitSet.toLongArray()}, a read of the shared words (#1306).
     *
     * @param receiver the bit set the call was made on
     * @return what the call it replaced returns
     */
    public static long[] bitSetToLongArray(BitSet receiver) {
        ControlledSchedule.point();
        record(receiver, "toLongArray", false);
        return receiver.toLongArray();
    }

    /**
     * Weaves {@code BitSet.toByteArray()}, a read of the shared words (#1306).
     *
     * @param receiver the bit set the call was made on
     * @return what the call it replaced returns
     */
    public static byte[] bitSetToByteArray(BitSet receiver) {
        ControlledSchedule.point();
        record(receiver, "toByteArray", false);
        return receiver.toByteArray();
    }

    /**
     * Weaves {@code BitSet.equals(Object)}, a read of the shared words (#1306).
     *
     * @param receiver the bit set the call was made on
     * @param other the object compared with the receiver
     * @return what the call it replaced returns
     */
    public static boolean bitSetEquals(BitSet receiver, @Nullable Object other) {
        ControlledSchedule.point();
        record(receiver, "equals", false);
        return receiver.equals(other);
    }

    /**
     * Weaves {@code BitSet.hashCode()}, a read of the shared words (#1306).
     *
     * @param receiver the bit set the call was made on
     * @return what the call it replaced returns
     */
    public static int bitSetHashCode(BitSet receiver) {
        ControlledSchedule.point();
        record(receiver, "hashCode", false);
        return receiver.hashCode();
    }

    /**
     * Weaves {@code BitSet.clone()}, a read of the shared words (#1306).
     *
     * @param receiver the bit set the call was made on
     * @return what the call it replaced returns
     */
    public static Object bitSetClone(BitSet receiver) {
        ControlledSchedule.point();
        record(receiver, "clone", false);
        return receiver.clone();
    }

    /**
     * What the hook of a map's call for one key does after its scheduling point and before the call, where the map's class
     * orders nobody and has no check-then-act of its own to judge: {@link AgentHttpHeadersHooks}.
     */
    static void keyedCall(Map<?, ?> receiver, @Nullable Object key, String operation, boolean isWrite) {
        Perturbation.key(receiver, key, isWrite); // a check-then-act on the key is a window (#2072)
        record(receiver, operation, isWrite);
    }

    /**
     * Weaves {@code Map.put}.
     *
     * @param receiver the map
     * @param key the key the woven call names, handed to the original call unchanged
     * @param value the value stored; a concurrent map publishes it to whoever later reads it back
     * @return the previous value
     */
    public static @Nullable Object mapPut(Map<Object, Object> receiver, Object key, Object value) {
        return put(receiver, key, value, false);
    }

    /**
     * Weaves {@code Properties.setProperty}, a {@code put} of two strings on a {@code Hashtable},
     * observed as one (#2095).
     *
     * @param receiver the properties, a {@code Hashtable}, so each call alone is atomic
     * @param key      the property name, matched with the pending check by equality
     * @param value    what the name is set to, released to whoever reads it back
     * @return the previous value
     */
    public static @Nullable Object propertiesSetProperty(java.util.Properties receiver, String key, String value) { // NOPMD LooseCoupling - the hook takes the class that declares the call
        return put(receiver, key, value, true);
    }

    /** {@link #mapPut}, through {@code setProperty} when {@code setProperty} is set (#2095). */
    private static @Nullable Object put(Map<Object, Object> receiver, Object key, Object value, boolean setProperty) {
        ControlledSchedule.point();
        Perturbation.key(receiver, key, true); // a check-then-act on the key is a window (#2072)
        record(receiver, setProperty ? "setProperty" : "put", true);
        actHalf(receiver, key, value, false);
        // A concurrent map publishes the value to whoever later reads it (HappensBefore): the
        // release comes before the put, so every get that can return the value finds it. The key
        // first, as in putIfAbsent: retract withdraws only this thread's last release, which must
        // be the value's when the put throws and stores nothing (#1418). The slot before both.
        HappensBefore.@Nullable Withdrawable slot = publishingSlot(receiver, key);
        publishingKey(receiver, key);
        boolean published = publishing(receiver, value);
        storingGuarded(receiver, value);
        boolean stored = false;
        try {
            NonAtomicConcurrentMapUpdateDetector claims = claimsFor(receiver);
            int round = claims != null ? claims.claimRound() : 0;
            Object walks = MapWalkHooks.underWay(receiver);
            MapWalkHooks.keyPassed(receiver, key);
            Object previous = setProperty
                    ? ((java.util.Properties) receiver).setProperty((String) key, (String) value)
                    : receiver.put(key, value);
            stored = true;
            storedFuture(receiver, key, value);
            if (previous == null) {
                MapWalkHooks.added(walks, receiver, key);
            }
            if (previous == null && claims != null) {
                claims.agentClaim(receiver, key, false, round);
            }
            return received(receiver, previous);
        } finally {
            if (!stored) {
                HappensBefore.withdraw(slot);
            }
            if (published && !stored) {
                HappensBefore.retract(value);
            }
        }
    }

    /**
     * Releases the (map, key) slot of a {@code ConcurrentHashMap} store, before it, and {@return
     * the release, for the caller to withdraw if nothing was stored, or {@code null} for none}
     * (#1540). A remapping function for the same key acquires the slot before it reads the value
     * it is handed, which orders it after the store as the map's per-key lock does. The slot, not
     * the value: one value stored under two keys must not order a function on one key after an
     * update through the other, which the per-key lock does not exclude (#1499). Only the maps
     * {@link AtomicMapUpdateTokens} gives a token to, so an overriding subclass orders nothing.
     */
    private static HappensBefore.@Nullable Withdrawable publishingSlot(Map<?, ?> receiver,
                                                                       @Nullable Object key) {
        if (!HappensBefore.publishesElements(receiver)) {
            return null;
        }
        return HappensBefore.releaseWithdrawable(AtomicMapUpdateTokens.tokenFor(receiver, key));
    }

    /**
     * Releases {@code key} on its way into {@code receiver}, as the value is: a walk of
     * {@code keySet()} reads it, and an object used as a key is published by the put like one
     * stored as a value (#1294).
     *
     * <p>Only a key whose class an application loader defined, and never an enum constant. A
     * {@code String}, a boxed number or an enum constant is one object shared by code that has
     * nothing to do with this map, so a release on it would order a thread that read the same
     * constant out of another map after this one, hiding a race on everything else between them.
     * Those types carry no woven field for the release to protect.
     *
     */
    private static void publishingKey(Object receiver, @Nullable Object key) {
        if (key != null && isTheProgramsOwn(key) && HappensBefore.publishesElements(receiver)) {
            HappensBefore.release(key);
        }
    }

    /** {@return whether {@code element} is no constant that code with nothing to do with it shares} */
    private static boolean isTheProgramsOwn(Object element) {
        return !(element instanceof Enum) && element.getClass().getClassLoader() != null;
    }

    /**
     * Orders the calling thread, which found {@code key} in {@code receiver}, after the thread that put it
     * there: through the (map, key) slot where the store had one, which an equal key finds too, and else
     * through the key itself, on the terms {@link #publishingKey} releases it.
     */
    private static void keyFound(Map<?, ?> receiver, @Nullable Object key) {
        Object slot = AtomicMapUpdateTokens.knownTokenFor(receiver, key);
        if (slot != null) {
            HappensBefore.acquire(slot);
        } else if (key != null && isTheProgramsOwn(key) && HappensBefore.publishesElements(receiver)) {
            HappensBefore.acquire(key);
        }
    }

    /** As {@link #keyFound}, for an element of a collection: one of a concurrent key set is a key of its map. */
    private static void elementFound(Collection<?> receiver, @Nullable Object element) {
        if (receiver instanceof ConcurrentHashMap.KeySetView<?, ?> keys) { // NOPMD LooseCoupling - it alone names its map
            keyFound(keys.getMap(), element);
        } else if (element != null && isTheProgramsOwn(element)) {
            received(receiver, element);
        }
    }

    /** {@link #publishingSlot} for an element on its way into a concurrent key set, {@code null} for any other. */
    private static HappensBefore.@Nullable Withdrawable publishingSlot(Collection<?> receiver,
                                                                       @Nullable Object element) {
        return receiver instanceof ConcurrentHashMap.KeySetView<?, ?> keys // NOPMD LooseCoupling - it alone names its map
                ? publishingSlot(keys.getMap(), element) : null;
    }

    /**
     * Weaves {@code EnumMap.put}, whose key is narrowed to {@code Enum}: the same record as
     * {@link #mapPut}.
     *
     * @param receiver the map
     * @param key      the constant the value is stored under
     * @param value    the value to store, or {@code null}
     * @return the value the constant mapped to before, or {@code null} for none
     * @since 1.14.3
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static @Nullable Object enumMapPut(java.util.EnumMap receiver, Enum key, Object value) { // NOPMD LooseCoupling - the hook takes the class that declares the narrowed put
        return mapPut((Map<Object, Object>) receiver, key, value);
    }

    /**
     * Weaves {@code Map.get}.
     *
     * @param receiver the map
     * @param key the key the woven call names, handed to the original call unchanged
     * @return the mapped value
     */
    public static @Nullable Object mapGet(Map<Object, Object> receiver, Object key) {
        ControlledSchedule.point();
        Perturbation.key(receiver, key, false); // a check-then-act on the key is a window (#2072)
        record(receiver, "get", false);
        Object value = receiver.get(key);
        return seen(receiver, key, value, value == null);
    }

    /**
     * Weaves {@code Properties.getProperty(String)}, observed as a {@code get} (#2095): the check
     * half of a {@code getProperty} then {@code setProperty}.
     *
     * @param receiver the properties, a {@code Hashtable}, so each call alone is atomic
     * @param key      the property name, matched with a later write of the same name by equality
     * @return the value, or {@code null}
     */
    public static @Nullable String propertiesGetProperty(java.util.Properties receiver, String key) { // NOPMD LooseCoupling - the hook takes the class that declares the call
        ControlledSchedule.point();
        Perturbation.key(receiver, key, false); // a check-then-act on the key is a window (#2072)
        record(receiver, "getProperty", false);
        String value = receiver.getProperty(key);
        seen(receiver, key, value, value == null);
        return value;
    }

    /**
     * Weaves {@code Properties.getProperty(String, String)}, as {@link #propertiesGetProperty(
     * java.util.Properties, String)}; the very default handed back counts as the name found absent,
     * and is not received, since nothing came out of the map (#2095).
     *
     * @param receiver     the properties, a {@code Hashtable}, so each call alone is atomic
     * @param key          the property name, matched with a later write of the same name by equality
     * @param defaultValue what the caller gets back for a name with no value, compared by identity
     * @return the value, or {@code defaultValue}
     */
    @SuppressFBWarnings(value = "ES_COMPARING_PARAMETER_STRING_WITH_EQ",
            justification = "the default instance itself came back, which is what absent means here")
    public static @Nullable String propertiesGetProperty(java.util.Properties receiver, String key, // NOPMD LooseCoupling - the hook takes the class that declares the call
                                                         @Nullable String defaultValue) {
        ControlledSchedule.point();
        Perturbation.key(receiver, key, false); // a check-then-act on the key is a window (#2072)
        record(receiver, "getProperty", false);
        String value = receiver.getProperty(key, defaultValue);
        @SuppressWarnings("ReferenceEquality") // the default instance itself, not an equal string
        boolean absent = value == defaultValue; // NOPMD CompareObjectsWithEquals - the default instance came back
        if (absent) {
            checkHalf(receiver, key, true, true);
            valueSeen(receiver, key, null);
            return value;
        }
        seen(receiver, key, value, false);
        return value;
    }

    /** The check half, the value seen and the value received, of a keyed read that returned {@code value}. */
    private static @Nullable Object seen(Map<Object, Object> receiver, Object key, @Nullable Object value,
                                         boolean absent) {
        checkHalf(receiver, key, absent, true);
        valueSeen(receiver, key, value);
        return received(receiver, value);
    }

    /**
     * Weaves {@code Map.replace(K, V)}, a {@code put} that stores only over a present key (#2095).
     * It is a window like {@code put}, and when it stored, the act half of a check-then-act: a
     * {@code get} then {@code replace} of a value built from it loses an update as a {@code put}
     * would. On a map that holds no null value ({@code ConcurrentMap}, {@code Hashtable}), a
     * {@code null} back means the key was absent: nothing was stored, so nothing is published or
     * acted on. Any other map may have stored over a key mapped to {@code null}, so its release stays
     * (a missed race at worst, never a false one), and it acts on nothing.
     *
     * @param receiver the map
     * @param key      the key whose present value is overwritten, matched with the pending check by equality
     * @param value    what goes in over a present key, released to whoever reads it back
     * @return the value replaced, or {@code null} when the key was absent
     */
    public static @Nullable Object mapReplace(Map<Object, Object> receiver, Object key, Object value) {
        ControlledSchedule.point();
        Perturbation.key(receiver, key, true); // a check-then-act on the key is a window (#2072)
        record(receiver, "replace", true);
        HappensBefore.@Nullable Withdrawable slot = publishingSlot(receiver, key);
        boolean published = publishing(receiver, value);
        storingGuarded(receiver, value);
        boolean stored = false;
        try {
            MapWalkHooks.keyPassed(receiver, key);
            Object previous = receiver.replace(key, value);
            stored = previous != null || !nullFree(receiver);
            if (previous != null) {
                storedFuture(receiver, key, value);
                missSettled(receiver, key); // over a value there is, so over no invalidation (#1945)
                actHalf(receiver, key, value, false);
            }
            return received(receiver, previous);
        } finally {
            if (!stored) {
                HappensBefore.withdraw(slot);
            }
            if (published && !stored) {
                HappensBefore.retract(value);
            }
        }
    }

    /**
     * Weaves {@code Map.replace(K, V, V)}, a compare-and-swap of one key (#2095). It stays a window,
     * as {@code putIfAbsent} does, since the value it compares against was read before it and may
     * have gone stale; but it is never the act half of a check-then-act, being the fix for one. A
     * swap that went through consumes the thread's pending check, so the {@code get} of a retry loop
     * does not pair with a later write.
     *
     * @param receiver the map
     * @param key      the key swapped, whose pending check on this map the swap consumes
     * @param oldValue what the caller read before, compared with what the key holds now
     * @param newValue what goes in when the comparison holds, released to whoever reads it back
     * @return whether the value was replaced
     */
    public static boolean mapReplace(Map<Object, Object> receiver, Object key, Object oldValue, Object newValue) {
        ControlledSchedule.point();
        Perturbation.key(receiver, key, true); // a read value goes stale between the get and the swap (#2072)
        record(receiver, "replace", true);
        HappensBefore.@Nullable Withdrawable slot = publishingSlot(receiver, key);
        boolean published = publishing(receiver, newValue);
        storingGuarded(receiver, newValue);
        boolean stored = false;
        try {
            MapWalkHooks.keyPassed(receiver, key);
            stored = receiver.replace(key, oldValue, newValue);
            if (stored) {
                storedFuture(receiver, key, newValue);
                checkSettled(receiver, key);
            }
            return stored;
        } finally {
            if (!stored) {
                HappensBefore.withdraw(slot);
            }
            if (published && !stored) {
                HappensBefore.retract(newValue);
            }
        }
    }

    /**
     * Weaves {@code Map.putAll} (#2095): a write of the map, and on a map that publishes its values,
     * each key and value is released before the call, as {@link #mapPut} releases one. When the call
     * throws part way, as a {@code ConcurrentHashMap} does at a null value, the release of every
     * entry the map does not hold afterwards is withdrawn (#1418). Reading the source is the
     * recording path, so whatever it throws is dropped and the call reports it. It is read here alone,
     * since it may build its values as they are read, and what was read is what goes into a map whose
     * {@code putAll} is the JDK's, as {@link #readOnce} does for an {@code addAll}.
     *
     * @param receiver the map copied into
     * @param entries  the mappings copied, each published as a put of one would be
     */
    public static void mapPutAll(Map<Object, Object> receiver, Map<?, ?> entries) {
        ControlledSchedule.point();
        record(receiver, "putAll", true);
        AgentCopyHooks.addingAll(receiver, entries, JDK_PUT_ALL);
        claimsUntracked(receiver);
        NonAtomicConcurrentMapUpdateDetector detector =
                AsyncTestContext.currentNonAtomicConcurrentMapUpdateDetector();
        if (detector != null) {
            detector.agentMissesSettled(receiver);
        }
        if (entries == null || !HappensBefore.publishesElements(receiver)) {
            receiver.putAll(entries == null ? null : handedOver(receiver, entries));
            return;
        }
        List<Object[]> released = new ArrayList<>();
        Map<?, ?> source = entries;
        try {
            for (Map.Entry<?, ?> entry : entries.entrySet()) {
                Object key = entry.getKey();
                Object value = received(entries, entry.getValue());
                HappensBefore.@Nullable Withdrawable slot = publishingSlot(receiver, key);
                publishingKey(receiver, key);
                MapWalkHooks.keyPassed(receiver, key);
                released.add(new Object[] {key, value, slot, HappensBefore.releaseWithdrawable(value)});
            }
            if (JDK_PUT_ALL.get(receiver.getClass())) {
                source = new EntriesRead(released);
            }
        } catch (RuntimeException unreadable) { // NOPMD AvoidCatchingGenericException - putAll below reports it
            // nothing published past here
        }
        Object walks = MapWalkHooks.underWay(receiver);
        List<Object> added = walks == null ? List.of()
                : MapWalkHooks.lacking(walks, receiver, released.stream().map(entry -> entry[0]).toList());
        boolean completed = false;
        try {
            receiver.putAll(source);
            completed = true;
            for (Object key : added) {
                MapWalkHooks.added(walks, receiver, key);
            }
        } finally {
            if (!completed) {
                withdrawWhatPutAllDidNotStore(receiver, released);
            }
        }
    }

    /**
     * {@return what to put into the plain map {@code receiver} in place of {@code entries}} Each value is received as a
     * {@code get} from the source would receive it, and under a lock released as a {@code put} would release it (#1752).
     * That takes reading the source, so it is read once, like an {@code addAll}'s ({@link #readOnce}), and only where
     * one of the two applies.
     */
    private static Map<?, ?> handedOver(Map<Object, Object> receiver, Map<?, ?> entries) {
        if (!handsOver(entries) || !JDK_PUT_ALL.get(receiver.getClass())) {
            return entries;
        }
        List<Object[]> read = new ArrayList<>();
        try {
            for (Map.Entry<?, ?> entry : entries.entrySet()) {
                read.add(new Object[] {entry.getKey(), received(entries, entry.getValue())});
            }
        } catch (RuntimeException unreadable) { // NOPMD AvoidCatchingGenericException - putAll reads it too and reports it
            return entries;
        }
        for (Object[] entry : read) {
            storingGuarded(receiver, entry[1]);
        }
        return new EntriesRead(read);
    }

    /** The entries a {@code putAll} hook read, in order, for the call to store: looks no key up, so asks none. */
    private static final class EntriesRead extends AbstractMap<Object, Object> {
        private final List<Object[]> read;

        EntriesRead(List<Object[]> read) {
            this.read = read;
        }

        @Override
        public Set<Map.Entry<Object, Object>> entrySet() {
            return new AbstractSet<>() {
                @Override
                public Iterator<Map.Entry<Object, Object>> iterator() {
                    Iterator<Object[]> each = read.iterator();
                    return new Iterator<>() {
                        @Override
                        public boolean hasNext() {
                            return each.hasNext();
                        }

                        @Override
                        public Map.Entry<Object, Object> next() {
                            Object[] entry = each.next();
                            return new SimpleImmutableEntry<>(entry[0], entry[1]);
                        }
                    };
                }

                @Override
                public int size() {
                    return read.size();
                }
            };
        }
    }

    /** Withdraws the releases of the entries a {@code putAll} that threw left out of {@code receiver}. */
    @SuppressWarnings("ReferenceEquality") // the very value released
    private static void withdrawWhatPutAllDidNotStore(Map<Object, Object> receiver, List<Object[]> released) {
        for (Object[] entry : released) {
            try {
                if (receiver.get(entry[0]) != entry[1]) { // NOPMD CompareObjectsWithEquals - the instance released
                    HappensBefore.withdraw((HappensBefore.Withdrawable) entry[2]);
                    HappensBefore.withdraw((HappensBefore.Withdrawable) entry[3]);
                }
            } catch (RuntimeException unreadable) { // NOPMD AvoidCatchingGenericException - recording never fails the caller
                // a key the map refuses to look up was not stored either; its release stays
            }
        }
    }

    /** {@return the last invalidation's position, read before a store calls the map (#1945)} */
    private static long invalidationsSoFar() {
        NonAtomicConcurrentMapUpdateDetector detector =
                AsyncTestContext.currentNonAtomicConcurrentMapUpdateDetector();
        return detector != null ? detector.agentNow() : 0;
    }

    /** Tells the check-then-act detector that the map itself computes {@code key}'s value now (#1945). */
    private static void missSettled(Map<Object, Object> receiver, @Nullable Object key) {
        NonAtomicConcurrentMapUpdateDetector detector =
                AsyncTestContext.currentNonAtomicConcurrentMapUpdateDetector();
        if (detector != null) {
            detector.agentMissSettled(receiver, key);
        }
    }

    /** {@return whether {@code map} holds no null value, so a null back from it means absent} */
    private static boolean nullFree(Map<?, ?> map) {
        return map instanceof java.util.concurrent.ConcurrentMap || map instanceof java.util.Hashtable;
    }

    /**
     * Hands a compare-and-swap that went through to the check-then-act detector, which drops this
     * thread's pending check only when it is on the same map and key (#2095).
     */
    private static void checkSettled(Map<Object, Object> receiver, @Nullable Object key) {
        NonAtomicConcurrentMapUpdateDetector detector =
                AsyncTestContext.currentNonAtomicConcurrentMapUpdateDetector();
        if (detector != null && selfSynchronized(receiver)) {
            detector.agentCheckSettled(receiver, key);
        }
    }

    /**
     * Weaves {@code Map.remove}.
     *
     * @param receiver the map
     * @param key the key the woven call names, handed to the original call unchanged
     * @return the removed value
     */
    public static @Nullable Object mapRemove(Map<Object, Object> receiver, Object key) {
        ControlledSchedule.point();
        Perturbation.key(receiver, key, true); // a check-then-act on the key is a window (#2072)
        record(receiver, "remove", true);
        actHalf(receiver, key, null, true);
        NonAtomicConcurrentMapUpdateDetector claims = claimsFor(receiver);
        int round = claims != null ? claims.claimRound() : 0;
        NonAtomicConcurrentMapUpdateDetector detector =
                AsyncTestContext.currentNonAtomicConcurrentMapUpdateDetector();
        long started = detector != null ? detector.agentPosition() : 0;
        MapWalkHooks.keyPassed(receiver, key);
        Object removed = receiver.remove(key);
        if (removed != null && claims != null) {
            claims.agentClaim(receiver, key, true, round);
        }
        if (detector != null) {
            if (removed == null) {
                detector.agentInvalidated(receiver, key, false, started);
            } else {
                detector.agentRemoved(receiver, key);
            }
        }
        return received(receiver, removed);
    }

    /**
     * Weaves {@code Map.clear}, a write to the map as {@code Collection.clear} is, and an
     * invalidation a value loaded before it may be put back over (#1945).
     *
     * @param receiver the map
     */
    public static void mapClear(Map<Object, Object> receiver) {
        ControlledSchedule.point();
        record(receiver, "clear", true);
        NonAtomicConcurrentMapUpdateDetector detector =
                AsyncTestContext.currentNonAtomicConcurrentMapUpdateDetector();
        long started = 0;
        if (detector != null) {
            detector.agentClearing(receiver);
            started = detector.agentPosition();
        }
        receiver.clear();
        if (detector != null) {
            detector.agentInvalidated(receiver, null, true, started);
        }
    }

    /**
     * Tells the run that a future went into a JDK map under {@code key} (#1803), so a future still
     * there, pending, at the end of the run is reported. Only a JDK map: the run reads it again then,
     * and another map's {@code get} is code the run would execute after its last round.
     */
    private static void storedFuture(Map<Object, Object> receiver, Object key, @Nullable Object value) {
        if (!(value instanceof CompletableFuture<?> future) || receiver.getClass().getClassLoader() != null) {
            return;
        }
        se.deversity.asynctest.diagnostics.CompletableFutureCompletionLeakDetector leaks =
                AsyncTestContext.currentCompletableFutureCompletionLeakDetector();
        if (leaks != null) {
            leaks.recordObservedFutureStored(future, receiver, key);
        }
    }

    /**
     * Tells the run that a future is going into a JDK collection or queue (#1854), so one still in it,
     * pending, at the end of the run is reported. Only a JDK one, as {@link #storedFuture} asks of a
     * map: the run walks it then. Before the store is early enough, since only the end of the run asks.
     */
    private static void addingFuture(Collection<Object> receiver, @Nullable Object element) {
        if (!(element instanceof CompletableFuture<?> future) || receiver.getClass().getClassLoader() != null) {
            return;
        }
        se.deversity.asynctest.diagnostics.CompletableFutureCompletionLeakDetector leaks =
                AsyncTestContext.currentCompletableFutureCompletionLeakDetector();
        if (leaks != null) {
            leaks.recordObservedFutureAdded(future, receiver);
        }
    }

    /**
     * Tells the run about every future of an {@code addAll} (#1854), as {@link #addingFuture} does for
     * one. The source is read once more for it, so only a JDK one is: walking another runs its code. A JDK
     * receiver is given a copy of any other ({@link #readOnce}).
     */
    private static void addingFutures(Collection<Object> receiver, @Nullable Collection<?> elements) {
        if (elements == null || receiver.getClass().getClassLoader() != null
                || elements.getClass().getClassLoader() != null
                || AsyncTestContext.currentCompletableFutureCompletionLeakDetector() == null) {
            return;
        }
        try {
            for (Object element : elements) {
                addingFuture(receiver, element);
            }
        } catch (RuntimeException ignored) { // NOPMD - recording never fails the caller
            // addAll reads the same source next and reports what is wrong with it.
        }
    }

    /**
     * Tells the run that a future lost a {@code putIfAbsent} and was dropped (#1741), unless the map
     * already held that same future.
     */
    @SuppressWarnings("ReferenceEquality") // the same object, not an equal one
    private static void droppedFuture(Object present, Object offered) {
        if (present == offered || !(offered instanceof CompletableFuture<?> loser)) { // NOPMD CompareObjectsWithEquals - the same object, not an equal one
            return;
        }
        se.deversity.asynctest.diagnostics.CompletableFutureCompletionLeakDetector leaks =
                AsyncTestContext.currentCompletableFutureCompletionLeakDetector();
        if (leaks != null) {
            leaks.recordObservedFutureDropped(loser);
        }
    }

    /**
     * {@return {@code value}, after acquiring what its entry published when the container orders it}
     * A plain container orders nothing, but an object taken out of it under a lock it was put in
     * under is ordered after that put (#1752).
     */
    static @Nullable Object received(Object receiver, @Nullable Object value) {
        if (value == null) {
            return null;
        }
        if (HappensBefore.publishesElements(receiver)) {
            HappensBefore.acquire(value);
            AgentConcurrencyUtilHooks.tookFrom(receiver, value);
        } else {
            HappensBefore.acquireGuarded(receiver, ELEMENTS, value);
        }
        return value;
    }

    /** {@return whether {@code container} hands over what passes through it now: by itself, or under a lock (#1752)} */
    private static boolean handsOver(Object container) {
        return HappensBefore.publishesElements(container) || HappensBefore.holdsAnyLock();
    }

    /**
     * The name a plain container's elements are released and acquired under (#1752): one slot for
     * the whole container, since a pool takes an object from wherever it is.
     */
    private static final String ELEMENTS = "<elements>";

    /**
     * Releases {@code element} on its way into a plain container under each lock the thread holds
     * (#1752): a thread that takes that very object out of the same container under the same lock
     * has it only because this put it there. Before the call. Nothing under no lock.
     */
    static void storingGuarded(Object receiver, @Nullable Object element) {
        if (element != null && !HappensBefore.publishesElements(receiver)) {
            HappensBefore.releaseGuarded(receiver, ELEMENTS, element);
        }
    }

    /**
     * Acquires what a put of {@code element} into the same plain container under a lock held now
     * released (#1752). A queue or deque take; a container that orders what passes through it is
     * left to the queue's own hand-off.
     */
    private static void takenGuarded(Object receiver, @Nullable Object element) {
        if (element != null && !HappensBefore.publishesElements(receiver)) {
            HappensBefore.acquireGuarded(receiver, ELEMENTS, element);
        }
    }

    /**
     * Releases {@code element} on its way into {@code receiver}, when that container orders what
     * passes through it (#1294). Before the call, so every read that can return the element finds
     * the release.
     *
     * @return whether a release was made, for the caller to withdraw if the element did not go in
     */
    private static boolean publishing(Object receiver, @Nullable Object element) {
        if (element != null && HappensBefore.publishesElements(receiver)) {
            HappensBefore.release(element);
            return true;
        }
        return false;
    }

    /**
     * {@return {@code remapping}, releasing what it returns before the map stores it (#1294)}
     *
     * <p>The function acquires {@code slot}, the (map, key) token every store to the key releases,
     * before it reads the value it is handed, and releases it with what it returns (#1540). Not
     * the value itself: the model matches a release to an acquire by the object, so one value
     * stored under two keys would order a function on the second key after another thread's
     * update through the first, a race the per-key lock does not exclude
     * (AtomicMapUpdateWeavingTest, #1499). A map with no token orders nothing through its slots.
     * A plain map under a lock hands its values over as its {@code get} and {@code put} do (#1752).
     */
    private static BiFunction<Object, Object, Object> publishing(Map<Object, Object> receiver,
            BiFunction<Object, Object, Object> remapping, @Nullable Object slot) {
        if (remapping == null || !handsOver(receiver)) {
            return remapping;
        }
        if (!HappensBefore.publishesElements(receiver)) {
            return (key, old) -> {
                Object stored = remapping.apply(key, received(receiver, old));
                storingGuarded(receiver, stored);
                return stored;
            };
        }
        return (key, old) -> {
            if (old != null && slot != null) {
                // The value it is handed was stored through this slot (#1540).
                HappensBefore.acquire(slot);
            }
            Object stored = remapping.apply(key, old);
            if (stored != null && slot != null) {
                HappensBefore.release(slot);
            }
            HappensBefore.release(stored);
            return stored;
        };
    }

    /**
     * Weaves {@code Map.remove(Object, Object)}, the conditional removal.
     *
     * <p>A separate overload rather than a widening of the one above, because this one answers
     * whether it removed anything rather than handing back what it removed. It is a mutation
     * either way, which is the only thing the record call cares about, and it was unwoven while
     * its one-argument sibling was (#440).
     *
     * @param receiver the map
     * @param key      the key to remove
     * @param value    the value the entry must currently hold
     * @return whether the entry was removed
     */
    public static boolean mapRemove(Map<Object, Object> receiver, Object key, Object value) {
        ControlledSchedule.point();
        if (!(receiver instanceof java.util.concurrent.ConcurrentMap)) {
            // On a concurrent map this call checks and acts in one step, with no value read before
            // it: a pause before it splits nothing. putIfAbsent, compute and merge stay windows
            // there, since a value built or read between the get and the call goes stale.
            Perturbation.key(receiver, key, true); // a check-then-act on the key is a window (#2072)
        }
        record(receiver, "remove", true);
        // The entry removed is not the value passed, only equal to it: read the live one first, so
        // a member added to it after the map compared it can be told apart (#1955). Numbered before
        // the read, so the detector counts only adds that came after: an entry swapped in between
        // the read and the removal holds none of the members of the one read.
        NonAtomicConcurrentMapUpdateDetector detector = value instanceof Collection<?>
                ? AsyncTestContext.currentNonAtomicConcurrentMapUpdateDetector() : null;
        if (detector != null && !followsValues(receiver)) {
            detector = null;
        }
        long started = detector != null ? detector.agentRemovalStarts() : -1;
        NonAtomicConcurrentMapUpdateDetector claims = claimsFor(receiver);
        int round = claims != null ? claims.claimRound() : 0;
        Object monitor = started >= 0 ? NonAtomicConcurrentMapUpdateDetector.removalMonitorOf(receiver) : null;
        Object live;
        boolean removed;
        if (monitor == null) {
            live = started >= 0 ? liveValue(receiver, key) : null;
            MapWalkHooks.keyPassed(receiver, key);
            removed = receiver.remove(key, value);
        } else {
            // A Hashtable or synchronizedMap removes under this monitor, which it takes again
            // inside: held across both, the entry read is the one the removal compares (#2103).
            synchronized (monitor) {
                live = liveValue(receiver, key);
                removed = receiver.remove(key, value);
            }
        }
        if (removed) {
            MapWalkHooks.taken(receiver, key);
        }
        if (removed && claims != null) {
            claims.agentClaim(receiver, key, true, round);
        }
        if (removed && live != null && detector != null) {
            try {
                detector.agentValueUnlinked(receiver, key, live, value, started);
            } catch (RuntimeException | StackOverflowError judging) { // NOPMD AvoidCatchingGenericException - user contains, equals and toString run here; the removal already happened
                // best effort: the removal's answer is the caller's
            }
        }
        return removed;
    }

    /** The entry a conditional removal is about to compare, or {@code null} when reading it failed. */
    private static @Nullable Object liveValue(Map<Object, Object> receiver, @Nullable Object key) {
        try {
            return receiver.get(key);
        } catch (RuntimeException unreadable) { // the removal answers the caller, as it would have
            return null;
        }
    }

    /**
     * Weaves {@code Map.containsKey}.
     *
     * @param receiver the map
     * @param key the key the woven call names, handed to the original call unchanged
     * @return whether the key is present
     */
    public static boolean mapContainsKey(Map<Object, Object> receiver, Object key) {
        ControlledSchedule.point();
        Perturbation.key(receiver, key, false); // a check-then-act on the key is a window (#2072)
        record(receiver, "containsKey", false);
        boolean present = receiver.containsKey(key);
        checkHalf(receiver, key, !present, false);
        if (present) {
            keyFound(receiver, key);
        }
        return present;
    }

    /**
     * Weaves {@code Map.size}, the keyless check of {@code if (map.size() < LIMIT) map.put(k, v)}
     * (#1249).
     *
     * @param receiver the map
     * @return its size
     * @since 1.14.3
     */
    public static int mapSize(Map<Object, Object> receiver) {
        ControlledSchedule.point();
        int size = receiver.size();
        keylessCheck(receiver, false);
        NonAtomicConcurrentMapUpdateDetector detector =
                AsyncTestContext.currentNonAtomicConcurrentMapUpdateDetector();
        if (detector != null) {
            detector.agentSized(receiver);
        }
        return size;
    }

    /**
     * Weaves {@code Map.isEmpty}, the keyless check of {@code if (map.isEmpty()) map.put(k, v)}
     * (#1249).
     *
     * @param receiver the map
     * @return whether it is empty
     * @since 1.14.3
     */
    public static boolean mapIsEmpty(Map<Object, Object> receiver) {
        ControlledSchedule.point();
        boolean empty = receiver.isEmpty();
        keylessCheck(receiver, true);
        return empty;
    }

    // The atomic per-key updates (#1245). A ConcurrentHashMap runs the whole call under a lock
    // inside the JDK the lockset cannot see, so the call holds a per-(map, key) stand-in for it,
    // and a value mutated inside the function reads as guarded. Any other map is called as is,
    // and recorded as the write it is: on a plain map they are as unsafe as a put (#1499). The
    // record skips the maps that synchronize themselves, so the stand-in's maps are not recorded.

    /**
     * Weaves {@code Map.compute}.
     *
     * @param receiver the map
     * @param key the key the woven call names, handed to the original call unchanged
     * @param remapping the function
     * @return the new value
     */
    public static @Nullable Object mapCompute(Map<Object, Object> receiver, Object key,
            BiFunction<Object, Object, Object> remapping) {
        ControlledSchedule.point();
        Perturbation.key(receiver, key, true); // a check-then-act on the key is a window (#2072)
        record(receiver, "compute", true);
        claimsUntracked(receiver);
        missSettled(receiver, key);
        Object token = AtomicMapUpdateTokens.tokenFor(receiver, key);
        HeldLocks.acquired(token);
        MapWalkHooks.keyTaken(token);
        try {
            publishingKey(receiver, key);
            return received(receiver, MapWalkHooks.compute(receiver, key, publishing(receiver, remapping, token)));
        } finally {
            MapWalkHooks.keyGivenBack(token);
            HeldLocks.released(token);
        }
    }

    /**
     * Weaves {@code Map.computeIfPresent}.
     *
     * @param receiver the map
     * @param key the key the woven call names, handed to the original call unchanged
     * @param remapping the function
     * @return the new value
     */
    public static @Nullable Object mapComputeIfPresent(Map<Object, Object> receiver, Object key,
            BiFunction<Object, Object, Object> remapping) {
        ControlledSchedule.point();
        Perturbation.key(receiver, key, true); // a check-then-act on the key is a window (#2072)
        record(receiver, "computeIfPresent", true);
        claimsUntracked(receiver);
        missSettled(receiver, key);
        Object token = AtomicMapUpdateTokens.tokenFor(receiver, key);
        HeldLocks.acquired(token);
        MapWalkHooks.keyTaken(token);
        try {
            return received(receiver,
                    MapWalkHooks.computeIfPresent(receiver, key, publishing(receiver, remapping, token)));
        } finally {
            MapWalkHooks.keyGivenBack(token);
            HeldLocks.released(token);
        }
    }

    /**
     * Weaves {@code Map.computeIfAbsent}.
     *
     * @param receiver the map
     * @param key the key the woven call names, handed to the original call unchanged
     * @param mapping the function
     * @return the current or computed value
     */
    public static @Nullable Object mapComputeIfAbsent(Map<Object, Object> receiver, Object key,
            Function<Object, Object> mapping) {
        ControlledSchedule.point();
        if (!(receiver instanceof java.util.concurrent.ConcurrentMap)) {
            // On a concurrent map this call checks and acts in one step, with no value read before
            // it: a pause before it splits nothing. putIfAbsent, compute and merge stay windows
            // there, since a value built or read between the get and the call goes stale.
            Perturbation.key(receiver, key, true); // a check-then-act on the key is a window (#2072)
        }
        record(receiver, "computeIfAbsent", true);
        claimsUntracked(receiver);
        missSettled(receiver, key);
        Object token = AtomicMapUpdateTokens.tokenFor(receiver, key);
        HeldLocks.acquired(token);
        try {
            publishingKey(receiver, key);
            Function<Object, Object> publishing = mapping;
            if (mapping != null && HappensBefore.publishesElements(receiver)) {
                publishing = absent -> {
                    Object stored = mapping.apply(absent);
                    if (stored != null && token != null) {
                        HappensBefore.release(token); // a store through the slot (#1540)
                    }
                    HappensBefore.release(stored);
                    return stored;
                };
            } else if (mapping != null && HappensBefore.holdsAnyLock()) {
                publishing = absent -> {
                    Object stored = mapping.apply(absent);
                    storingGuarded(receiver, stored); // as a put under that lock would (#1752)
                    return stored;
                };
            }
            Object walks = MapWalkHooks.underWay(receiver);
            java.util.concurrent.atomic.AtomicBoolean computed =
                    walks != null && publishing != null ? new java.util.concurrent.atomic.AtomicBoolean() : null;
            if (computed != null) {
                publishing = MapWalkHooks.noting(publishing, computed);
            }
            Object current = MapWalkHooks.computeIfAbsent(receiver, key, MapWalkHooks.holdingKey(token, publishing));
            if (computed != null && computed.get()) {
                MapWalkHooks.added(walks, receiver, key);
            }
            storedFuture(receiver, key, current);
            valueSeen(receiver, key, current);
            return received(receiver, current);
        } finally {
            HeldLocks.released(token);
        }
    }

    /**
     * Weaves {@code Map.merge}.
     *
     * @param receiver the map
     * @param key the key the woven call names, handed to the original call unchanged
     * @param value the value to merge
     * @param remapping the function
     * @return the new value
     */
    @SuppressWarnings("ReferenceEquality") // the same object went in, or it did not
    public static @Nullable Object mapMerge(Map<Object, Object> receiver, Object key, Object value,
            BiFunction<Object, Object, Object> remapping) {
        ControlledSchedule.point();
        Perturbation.key(receiver, key, true); // a check-then-act on the key is a window (#2072)
        record(receiver, "merge", true);
        claimsUntracked(receiver);
        missSettled(receiver, key);
        Object token = AtomicMapUpdateTokens.tokenFor(receiver, key);
        HeldLocks.acquired(token);
        MapWalkHooks.keyTaken(token);
        try {
            // An absent key stores the value itself, so it is released first; a present one
            // stores what the function returns, and the value's release is withdrawn if no other
            // release followed it. The key goes first, so the value's stays the last to withdraw.
            // An absent key stores the value through the slot without calling the function (#1540).
            HappensBefore.@Nullable Withdrawable slot = publishingSlot(receiver, key);
            publishingKey(receiver, key);
            boolean published = publishing(receiver, value);
            storingGuarded(receiver, value);
            boolean completed = false;
            Object merged = null;
            try {
                merged = MapWalkHooks.merge(receiver, key, value, publishing(receiver, remapping, token));
                completed = true;
            } finally {
                // A merge that threw, from the map or the function, stored nothing (#1418).
                if (!completed) {
                    HappensBefore.withdraw(slot);
                }
                if (published && (!completed || merged != value)) { // NOPMD CompareObjectsWithEquals - the same object went in, or it did not
                    HappensBefore.retract(value);
                }
            }
            return received(receiver, merged);
        } finally {
            MapWalkHooks.keyGivenBack(token);
            HeldLocks.released(token);
        }
    }

    /**
     * Weaves {@code Collection.add}.
     *
     * @param receiver the collection
     * @param element the element added, handed to the original call unchanged
     * @return whether it changed
     */
    public static boolean collectionAdd(Collection<Object> receiver, Object element) {
        return collectionAdd(receiver, element, null);
    }

    /**
     * Weaves {@code Collection.add}, with the enclosing method's own monitor (#796).
     *
     * @param receiver the collection
     * @param element the element added, handed to the original call unchanged
     * @param monitor the enclosing method's own monitor, {@code this} or a static synchronized method's class, counted when this thread holds it; {@code null} for none
     * @return whether it changed
     */
    public static boolean collectionAdd(Collection<Object> receiver, Object element,
                                        @Nullable Object monitor) {
        ControlledSchedule.point();
        record(receiver, "add", true);
        addingToSynchronizedList(receiver, element);
        if (receiver instanceof Queue) {
            // Queue.add is an offer that throws instead of returning false (#630).
            TelemetryRegistry.ownershipOffered(element, receiver, monitor);
        storingGuarded(receiver, element);
            elementAdding(receiver, element); // a queue held as a map's value loses members too (#2102)
            boolean added = false;
            try {
                added = receiver.add(element);
            } finally {
                if (!added) { // refused, or the call threw: nothing was handed over (#742)
                    TelemetryRegistry.ownershipRefused(element, receiver);
                }
            }
            return added;
        }
        HappensBefore.@Nullable Withdrawable slot = publishingSlot(receiver, element);
        boolean published = publishing(receiver, element);
        storingGuarded(receiver, element);
        // Numbered before it stores (#1955): numbered after, a removal judged in between finds the
        // element in the set under this thread's older, confirmed add of an equal one.
        elementAdding(receiver, element);
        boolean added = false;
        try {
            added = receiver.add(element);
        } finally {
            if (!added) { // a set that already held an equal one: nothing went in
                HappensBefore.withdraw(slot);
                if (published) {
                    HappensBefore.retract(element);
                }
            }
        }
        if (!added) { // and this thread found that one there
            elementFound(receiver, element);
        }
        return added;
    }

    /**
     * Weaves {@code Collection.remove}.
     *
     * @param receiver the collection
     * @param element the element looked for, matched by the receiver's own equality
     * @return whether it changed
     */
    public static boolean collectionRemove(Collection<Object> receiver, Object element) {
        return collectionRemove(receiver, element, null);
    }

    /**
     * Weaves {@code Collection.remove}, with the enclosing method's own monitor (#796).
     *
     * @param receiver the collection
     * @param element the element looked for, matched by the receiver's own equality
     * @param monitor the enclosing method's own monitor, {@code this} or a static synchronized method's class, counted when this thread holds it; {@code null} for none
     * @return whether it changed
     */
    public static boolean collectionRemove(Collection<Object> receiver, Object element,
                                           @Nullable Object monitor) {
        ControlledSchedule.point();
        record(receiver, "remove", true);
        boolean removed = receiver.remove(element);
        if (removed && receiver instanceof Queue) {
            // Out of the queue and in the remover's hands, like a poll that named its element
            // (#692). The argument stands for the element: a queue matches by equals, and an
            // equal stand-in is a reference the remover already holds alone.
            TelemetryRegistry.ownershipTaken(element, receiver, monitor);
        }
        return removed;
    }

    /**
     * Weaves {@code Collection.addAll}: on a queue, an offer of every element (#692).
     *
     * <p>The elements are read before the call, for the reason every offer is published first:
     * the take that removes one has to drain after it. Reading them is the recording path, so
     * whatever it throws is dropped and the call itself decides what the caller sees.
     *
     * <p>A queue whose {@code addAll} is {@code AbstractQueue}'s, every bounded
     * {@code BlockingQueue} in the JDK among them, is filled here one {@code add} at a time, which
     * is what its own {@code addAll} does, so an element it refuses withdraws its release and the
     * ones after it are never offered (#806). A queue with an {@code addAll} of its own keeps it,
     * since it may link the batch in a way no loop here reproduces; when that call throws part way,
     * as {@code LinkedBlockingDeque}'s does past its capacity, every offered element the queue
     * does not hold afterwards withdraws its release ({@link #withdrawWhatDidNotGoIn}). Any other
     * collection that publishes its elements withdraws every release when its {@code addAll}
     * returns {@code false}, and the release of every element it does not hold when the call
     * throws part way (#1425).
     *
     * @param receiver the collection
     * @param elements the elements to add
     * @return whether the collection changed
     * @since 1.12.2
     */
    public static boolean collectionAddAll(Collection<Object> receiver,
                                           Collection<? extends Object> elements) {
        return collectionAddAll(receiver, elements, null);
    }

    /**
     * {@link #collectionAddAll(Collection, Collection)} with the enclosing method's own monitor,
     * which the weaver passes because a {@code synchronized} method takes it with no instruction
     * (#796).
     *
     * @param receiver the collection
     * @param elements the elements to add
     * @param monitor  the enclosing method's own monitor, {@code this} or a static synchronized
     *                 method's class, counted when this thread holds it; {@code null} for none
     * @return whether the collection changed
     * @since 1.12.3
     */
    public static boolean collectionAddAll(Collection<Object> receiver,
                                           Collection<? extends Object> elements,
                                           @Nullable Object monitor) {
        ControlledSchedule.point();
        record(receiver, "addAll", true);
        AgentCopyHooks.addingAll(receiver, elements, JDK_ADD_ALL);
        if (receiver instanceof Queue && Boolean.TRUE.equals(ADDS_ONE_BY_ONE.get(receiver.getClass()))) {
            return addEach(receiver, elements, monitor);
        }
        return addTogether(receiver, readOnce(receiver, elements), monitor);
    }

    /** Per collection class: whether the {@code addAll} that runs on it is the JDK's. */
    private static final ClassValue<Boolean> JDK_ADD_ALL = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return declaredByTheJdk(type, "addAll", Collection.class);
        }
    };

    /** Per map class: whether the {@code putAll} that runs on it is the JDK's. */
    private static final ClassValue<Boolean> JDK_PUT_ALL = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return declaredByTheJdk(type, "putAll", Map.class);
        }
    };

    private static boolean declaredByTheJdk(Class<?> type, String name, Class<?> parameter) {
        try {
            return type.getMethod(name, parameter).getDeclaringClass().getClassLoader() == null;
        } catch (NoSuchMethodException | LinkageError unreadable) {
            return false; // not known to be, so the receiver gets the caller's own source
        }
    }

    /**
     * {@return what to add in place of {@code elements}} The hook reads the source before the call that
     * stores it, and a source that builds its elements as it is read, a lazy view, would then build them
     * twice and hand over objects the hook never saw. So where the hook reads it, the source is copied
     * here, once, and the copy is what goes in. Its class is not asked: a JDK view may stand over a lazy
     * source (#2225). A receiver whose {@code addAll} is not the JDK's gets the caller's own source, since
     * it may ask what that is, and so does one added to itself, which a queue refuses. One that cannot be
     * read is left for {@code addAll} to fail on.
     */
    @SuppressWarnings("ReferenceEquality") // the source being the receiver itself
    private static Collection<? extends Object> readOnce(Collection<Object> receiver,
                                                         Collection<? extends Object> elements) {
        if (elements == null || elements == receiver // NOPMD CompareObjectsWithEquals - itself, as a queue asks
                || !readsSource(receiver, elements) || !JDK_ADD_ALL.get(receiver.getClass())) {
            return elements;
        }
        try {
            Object[] read = elements.toArray();
            return read == null ? elements : Arrays.asList(ReceivingIterators.handedOut(elements, read, false));
        } catch (RuntimeException unreadable) { // NOPMD - addAll reads the same source and reports it
            return elements;
        }
    }

    /** {@return whether an {@code addAll} into {@code receiver} has the hook read the elements first} */
    private static boolean readsSource(Collection<Object> receiver, Collection<? extends Object> elements) {
        return receiver instanceof Queue || HappensBefore.publishesElements(receiver) || handsOver(elements)
                || AsyncTestContext.currentCompletableFutureCompletionLeakDetector() != null
                || AsyncTestContext.currentNonAtomicConcurrentMapUpdateDetector() != null;
    }

    /** {@link #collectionAddAll(Collection, Collection, Object)} for a receiver that takes the batch whole. */
    private static boolean addTogether(Collection<Object> receiver, Collection<? extends Object> elements,
                                       @Nullable Object monitor) {
        if (receiver instanceof Queue && elements != null) {
            try {
                for (Object element : elements) {
                    TelemetryRegistry.ownershipOffered(element, receiver, monitor);
        storingGuarded(receiver, element);
                }
            } catch (RuntimeException ignored) { // NOPMD - recording never fails the caller
                // addAll below reads the same source and reports what is wrong with it.
            }
            boolean completed = false;
            addingFirstOf(receiver, elements);
            try {
                boolean changed = receiver.addAll(elements);
                completed = true;
                return changed;
            } finally {
                if (!completed) {
                    withdrawWhatDidNotGoIn(receiver, elements);
                }
            }
        }
        if (elements == null || !HappensBefore.publishesElements(receiver)) {
            addingFirstOf(receiver, elements);
            if (elements != null && HappensBefore.holdsAnyLock() && JDK_ADD_ALL.get(receiver.getClass())) {
                storingEachGuarded(receiver, elements);
            }
            return receiver.addAll(elements);
        }
        Object[] released = null;
        HappensBefore.@Nullable Withdrawable[] releases = null;
        HappensBefore.@Nullable Withdrawable[] slots = null;
        try {
            released = elements.toArray();
            releases = new HappensBefore.Withdrawable[released.length];
            slots = new HappensBefore.Withdrawable[released.length];
            for (int i = 0; i < released.length; i++) {
                slots[i] = publishingSlot(receiver, released[i]);
                releases[i] = HappensBefore.releaseWithdrawable(released[i]);
            }
        } catch (RuntimeException ignored) { // NOPMD - recording never fails the caller
            // addAll below reads the same source and reports what is wrong with it.
        }
        boolean changed = false;
        boolean completed = false;
        addingFirstOf(receiver, elements);
        try {
            changed = receiver.addAll(elements);
            completed = true;
            return changed;
        } finally {
            if (!changed && released != null && releases != null && slots != null) {
                withdrawFromBatch(receiver, released, releases, completed);
                withdrawFromBatch(receiver, released, slots, completed);
            }
        }
    }

    /** {@link #storingGuarded} for a batch. A source read already, see {@link #readOnce}, or one that cannot be read. */
    private static void storingEachGuarded(Collection<Object> receiver, Collection<? extends Object> elements) {
        try {
            for (Object element : elements) {
                storingGuarded(receiver, element);
            }
        } catch (RuntimeException unreadable) { // NOPMD - addAll reads the same source and reports it
            // nothing released past here
        }
    }

    /**
     * Withdraws the releases of a non-queue {@code addAll} for the elements that did not go in
     * (#1425): every one when the call returned {@code false}, since the collection did not
     * change, and every one {@code receiver} does not hold by identity when the call threw part
     * way. Runs only on those paths; what the walk throws is dropped, and the caller sees the
     * original result or exception.
     */
    private static void withdrawFromBatch(Collection<Object> receiver, Object[] elements,
                                          HappensBefore.@Nullable Withdrawable[] releases,
                                          boolean completed) {
        try {
            Set<Object> held = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            if (!completed) {
                held.addAll(receiver);
            }
            for (int i = 0; i < releases.length; i++) {
                if (!held.contains(elements[i])) {
                    HappensBefore.withdraw(releases[i]);
                }
            }
        } catch (RuntimeException ignored) { // NOPMD - recording never fails the caller
            // A collection that cannot be walked keeps every release, as it did before #1425.
        }
    }

    /**
     * Withdraws the release of every element of {@code elements} that {@code queue} does not hold,
     * after its own {@code addAll} threw part way (#806).
     *
     * <p>Held is judged by identity, by walking the queue. An element a consumer already took
     * reads as not held, and withdrawing its release then changes nothing, because the take has
     * acquired it already. An element equal to one the queue held before, but not the same object,
     * reads as not held and is withdrawn, which is right. Runs only on the exception path; what
     * the walk throws is dropped, and the caller sees the original exception.
     */
    private static void withdrawWhatDidNotGoIn(Collection<Object> queue, Collection<? extends Object> elements) {
        try {
            Set<Object> held = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            held.addAll(queue);
            for (Object element : elements) {
                if (!held.contains(element)) {
                    TelemetryRegistry.ownershipRefused(element, queue);
                }
            }
        } catch (RuntimeException ignored) { // NOPMD - recording never fails the caller
            // A queue that cannot be walked now keeps every release, as it did before #806.
        }
    }

    /**
     * {@code AbstractQueue.addAll}, run here so each element is offered on its own (#806).
     *
     * <p>A queue that inherits {@code addAll} from {@code AbstractQueue} does exactly this: it
     * checks the source, then calls its own {@code add} once per element, and a bounded queue's
     * {@code add} throws at the first element that does not fit, with the earlier ones already in.
     * Running the same calls here puts each element's release right before its {@code add}, and
     * a refused element withdraws its release before the exception leaves, as a refused
     * {@code add} does. The elements after it were never offered and released nothing.
     */
    @SuppressWarnings("ReferenceEquality") // the source being the queue itself, as AbstractQueue asks
    private static boolean addEach(Collection<Object> receiver,
                                   Collection<? extends Object> elements,
                                   @Nullable Object monitor) {
        Objects.requireNonNull(elements); // AbstractQueue's own check, before anything is offered
        if (elements == receiver) { // NOPMD CompareObjectsWithEquals - AbstractQueue's own check
            throw new IllegalArgumentException();
        }
        boolean modified = false;
        boolean first = true;
        Consumer<Object> receiving = ReceivingIterators.receiving(elements);
        for (Object element : elements) { // the only read of the source, as AbstractQueue's is
            if (receiving != null) {
                receiving.accept(element);
            }
            if (first) {
                addingFirstOf(receiver, Collections.singletonList(element)); // once, before the first add stores
                first = false;
            } else {
                addingFuture(receiver, element);
            }
            TelemetryRegistry.ownershipOffered(element, receiver, monitor);
        storingGuarded(receiver, element);
            boolean added = false;
            try {
                added = receiver.add(element);
            } finally {
                if (!added) { // refused, or the call threw: nothing was handed over (#742)
                    TelemetryRegistry.ownershipRefused(element, receiver);
                }
            }
            modified |= added;
        }
        return modified;
    }

    /**
     * Weaves {@code Collection.removeIf}: on a queue, a removal that names no element, reported
     * like {@code drainTo} (#692). Every offer recorded into the queue before it is stale. Over a container that orders
     * what passes through it, each element is received before the predicate sees it (#2298).
     *
     * @param receiver the collection
     * @param filter   the predicate selecting what to remove
     * @return whether anything was removed
     * @since 1.12.2
     */
    public static boolean collectionRemoveIf(Collection<Object> receiver,
                                             Predicate<? super Object> filter) {
        ControlledSchedule.point();
        record(receiver, "removeIf", true);
        Consumer<Object> receiving = filter == null ? null : ReceivingIterators.receiving(receiver);
        boolean removed = receiver.removeIf(receiving == null ? filter : element -> {
            receiving.accept(element);
            return filter.test(element);
        });
        if (removed && receiver instanceof Queue) {
            TelemetryRegistry.ownershipDrained(receiver);
        }
        return removed;
    }

    /**
     * Weaves {@code List.sort}, a write whose comparator a synchronized wrapper calls under its lock (#2269).
     *
     * @param receiver   the list
     * @param comparator the order, or {@code null} for the natural one
     */
    public static void listSort(List<Object> receiver, java.util.@Nullable Comparator<? super Object> comparator) {
        ControlledSchedule.point();
        record(receiver, "sort", true);
        receiver.sort(comparator);
    }

    /**
     * Weaves {@code Collections.sort(List)}, which only calls {@code List.sort} (#2269).
     *
     * @param list sorted in place, by its elements' own order
     */
    public static void collectionsSort(List<Object> list) {
        listSort(list, null);
    }

    /**
     * Weaves {@code Collections.sort(List, Comparator)}, which only calls {@code List.sort} (#2269).
     *
     * @param list       sorted in place
     * @param comparator the order, or {@code null} for the natural one
     */
    public static void collectionsSort(List<Object> list, java.util.@Nullable Comparator<? super Object> comparator) {
        listSort(list, comparator);
    }

    /**
     * Weaves {@code List.replaceAll}, a write like {@link #listSort} (#2269). In a list that orders what passes through it
     * the operator receives each element, and what it returns is published as a {@code set} would publish it (#2298).
     *
     * @param receiver the list
     * @param operator what computes each new element
     */
    public static void listReplaceAll(List<Object> receiver, java.util.function.UnaryOperator<Object> operator) {
        ControlledSchedule.point();
        record(receiver, "replaceAll", true);
        if (operator == null || !handsOver(receiver)) {
            receiver.replaceAll(operator);
            return;
        }
        receiver.replaceAll(old -> {
            Object stored = operator.apply(received(receiver, old));
            publishing(receiver, stored);
            storingGuarded(receiver, stored);
            return stored;
        });
    }

    /**
     * Weaves {@code Map.replaceAll}, a write like {@link #listSort} (#2269). In a map that orders what passes through it
     * the function receives each value and publishes what it returns, as that of a {@code compute} does (#2298).
     *
     * @param receiver the map
     * @param function what computes each new value
     */
    public static void mapReplaceAll(Map<Object, Object> receiver,
                                     BiFunction<? super Object, ? super Object, ?> function) {
        ControlledSchedule.point();
        record(receiver, "replaceAll", true);
        if (function == null || !handsOver(receiver)) {
            receiver.replaceAll(function);
            return;
        }
        BiFunction<Object, Object, Object> replacing = function::apply;
        receiver.replaceAll((key, old) ->
                publishing(receiver, replacing, AtomicMapUpdateTokens.tokenFor(receiver, key)).apply(key, old));
    }

    /**
     * Weaves {@code Collection.contains}.
     *
     * @param receiver the collection
     * @param element the element looked for, matched by the receiver's own equality
     * @return whether present
     */
    public static boolean collectionContains(Collection<Object> receiver, Object element) {
        ControlledSchedule.point();
        record(receiver, "contains", false);
        MapWalkHooks.used(receiver, false);
        boolean found = receiver.contains(element);
        checkedSynchronizedList(receiver, element, found);
        if (found) {
            elementFound(receiver, element);
        }
        return found;
    }

    /**
     * Weaves {@code Collection.clear}.
     *
     * @param receiver the collection
     */
    public static void collectionClear(Collection<Object> receiver) {
        ControlledSchedule.point();
        record(receiver, "clear", true);
        receiver.clear();
    }

    /**
     * Weaves {@code List.get}.
     *
     * @param receiver the list
     * @param index the position read, handed on unchanged, so one out of range throws as the original call does
     * @return the element
     */
    public static @Nullable Object listGet(List<Object> receiver, int index) {
        ControlledSchedule.point();
        record(receiver, "get", false);
        return received(receiver, receiver.get(index));
    }

    /**
     * Weaves {@code List.set}.
     *
     * @param receiver the list
     * @param index the position written, handed on unchanged, so one out of range throws as the original call does
     * @param element the element stored at {@code index}, handed on unchanged
     * @return the previous element
     */
    public static @Nullable Object listSet(List<Object> receiver, int index, Object element) {
        ControlledSchedule.point();
        record(receiver, "set", true);
        addingFuture(receiver, element);
        publishing(receiver, element);
        storingGuarded(receiver, element);
        return received(receiver, receiver.set(index, element));
    }

    /**
     * Weaves {@code List.add(int, E)}, an insertion (#1752).
     *
     * @param receiver the list
     * @param index    where the element goes
     * @param element  the object put in, released under each lock the thread holds when the list
     *                 orders nothing itself
     * @since 1.15.1
     */
    public static void listAddAt(List<Object> receiver, int index, Object element) {
        ControlledSchedule.point();
        record(receiver, "add", true);
        boolean published = publishing(receiver, element);
        storingGuarded(receiver, element);
        // Numbered before it stores, like a set's add (#1955, #2102).
        elementAdding(receiver, element);
        boolean added = false;
        try {
            receiver.add(index, element);
            added = true;
        } finally {
            if (published && !added) {
                HappensBefore.retract(element);
            }
        }
    }

    /**
     * Weaves {@code List.remove(int)}, a take of the element at {@code index} (#1752).
     *
     * @param receiver the list
     * @param index    the position taken
     * @return the element removed
     * @since 1.15.1
     */
    public static @Nullable Object listRemoveAt(List<Object> receiver, int index) {
        ControlledSchedule.point();
        record(receiver, "remove", true);
        return received(receiver, receiver.remove(index));
    }

    /**
     * Weaves {@code Queue.offer}.
     *
     * @param receiver the queue
     * @param element the element added, handed to the original call unchanged
     * @return whether it was accepted
     */
    public static boolean queueOffer(Queue<Object> receiver, Object element) {
        return queueOffer(receiver, element, null);
    }

    /**
     * Weaves {@code Queue.offer}, with the enclosing method's own monitor (#796).
     *
     * @param receiver the queue
     * @param element the element added, handed to the original call unchanged
     * @param monitor the enclosing method's own monitor, {@code this} or a static synchronized method's class, counted when this thread holds it; {@code null} for none
     * @return whether it was accepted
     */
    public static boolean queueOffer(Queue<Object> receiver, Object element,
                                     @Nullable Object monitor) {
        ControlledSchedule.point();
        record(receiver, "offer", true);
        // Before the offer, so the take that removes the element drains after it (#630).
        TelemetryRegistry.ownershipOffered(element, receiver, monitor);
        storingGuarded(receiver, element);
        // Numbered before it stores, like a set's add (#1955, #2102).
        elementAdding(receiver, element);
        boolean accepted = false;
        try {
            accepted = receiver.offer(element);
        } finally {
            if (!accepted) { // refused, or the call threw: nothing was handed over (#742, #1418)
                TelemetryRegistry.ownershipRefused(element, receiver);
            }
        }
        return accepted;
    }

    /**
     * Weaves {@code Queue.poll}.
     *
     * @param receiver the queue
     * @return the head, or null
     */
    public static @Nullable Object queuePoll(Queue<Object> receiver) {
        return queuePoll(receiver, null);
    }

    /**
     * Weaves {@code Queue.poll}, with the enclosing method's own monitor (#796).
     *
     * @param receiver the queue
     * @param monitor the enclosing method's own monitor, {@code this} or a static synchronized method's class, counted when this thread holds it; {@code null} for none
     * @return the head, or null
     */
    public static @Nullable Object queuePoll(Queue<Object> receiver,
                                             @Nullable Object monitor) {
        ControlledSchedule.point();
        record(receiver, "poll", true);
        Object taken = receiver.poll();
        headSeen(receiver, taken);
        BlockingQueueDetector detector = queueDetector(receiver);
        if (detector != null) {
            detector.agentPolled(receiver);
        }
        // The element left the queue, so it is this thread's alone as far as the queue goes (#555).
        takenGuarded(receiver, taken);
        TelemetryRegistry.ownershipTaken(taken, receiver, monitor);
        return taken;
    }

    /**
     * Weaves {@code Queue.poll} where the call site dereferences the result without testing it for
     * {@code null} (#1278): the act half of a check-then-act, as {@code remove} is, rather than the
     * safe take {@link #queuePoll} records.
     *
     * @param receiver the queue
     * @return the head, or null
     * @since 1.15.0
     */
    public static @Nullable Object queuePollUnchecked(Queue<Object> receiver) {
        return queuePollUnchecked(receiver, null);
    }

    /**
     * {@link #queuePollUnchecked(Queue)} with the enclosing method's own monitor, as
     * {@link #queuePoll(Queue, Object)} takes it (#796).
     *
     * @param receiver the queue
     * @param monitor  the enclosing method's own monitor, counted when this thread holds it;
     *                 {@code null} for none
     * @return the head, or null
     * @since 1.15.0
     */
    public static @Nullable Object queuePollUnchecked(Queue<Object> receiver,
                                                      @Nullable Object monitor) {
        ControlledSchedule.point();
        record(receiver, "poll", true);
        Object taken = receiver.poll();
        headSeen(receiver, taken);
        BlockingQueueDetector detector = queueDetector(receiver);
        if (detector != null) {
            detector.agentUncheckedPoll(receiver, taken);
        }
        takenGuarded(receiver, taken);
        TelemetryRegistry.ownershipTaken(taken, receiver, monitor);
        return taken;
    }

    /**
     * Weaves {@code Queue.isEmpty} (#1249).
     *
     * @param receiver the queue
     * @return whether it was empty
     */
    public static boolean queueIsEmpty(Queue<Object> receiver) {
        ControlledSchedule.point();
        record(receiver, "isEmpty", false);
        // A queue held as a map's value, about to be dropped (#2115): numbered before the call, so
        // an add numbered after it and found in the queue was stored after the call read it.
        NonAtomicConcurrentMapUpdateDetector values = AsyncTestContext.currentNonAtomicConcurrentMapUpdateDetector();
        long checkedAt = values != null ? values.agentEmptinessChecking(receiver) : -1;
        boolean empty = receiver.isEmpty();
        if (values != null && checkedAt >= 0) {
            values.agentEmptinessSeen(receiver, empty, checkedAt);
        }
        BlockingQueueDetector detector = queueDetector(receiver);
        if (detector != null) {
            // The head this answer was about; null when a peer emptied the queue since, which
            // leaves no check pending. The peek is a call the user's code did not make, so it is
            // made only on a JDK queue, whose peek is documented to neither throw nor change
            // anything. Another BlockingQueue may forbid it (tomcat-jdbc's FairBlockingQueue
            // throws UnsupportedOperationException, #1598), and its isEmpty then records no check.
            detector.agentHeadCheck(receiver, empty || !isJdkClass(receiver) ? null : receiver.peek(), false);
        }
        return empty;
    }

    /** {@return whether {@code receiver} is an instance of a JDK class, whose documented behaviour the hooks can rely on} */
    private static boolean isJdkClass(Object receiver) {
        String name = receiver.getClass().getName();
        return name.startsWith("java.") || name.startsWith("javax.");
    }

    /**
     * Weaves {@code Queue.element} (#1249).
     *
     * @param receiver the queue
     * @return the head
     */
    public static Object queueElement(Queue<Object> receiver) {
        ControlledSchedule.point();
        record(receiver, "element", false);
        BlockingQueueDetector detector = queueDetector(receiver);
        Object head;
        try {
            head = receiver.element();
        } catch (NoSuchElementException empty) {
            if (detector != null) {
                detector.agentHeadTaken(receiver, null, true);
            }
            throw empty;
        }
        if (detector != null) {
            detector.agentHeadTaken(receiver, head, true);
        }
        return Objects.requireNonNull(received(receiver, head));
    }

    /**
     * The queue detector when {@code receiver} is a thread-safe queue whose check-then-act it
     * judges (#1249): a {@code BlockingQueue} or another {@code java.util.concurrent} queue. A
     * plain deque is left to the shared-collection detectors, which report it whatever the pair.
     */
    private static @Nullable BlockingQueueDetector queueDetector(Queue<Object> receiver) {
        if (!(receiver instanceof java.util.concurrent.BlockingQueue)
                && !receiver.getClass().getName().startsWith("java.util.concurrent.")) {
            return null;
        }
        return AsyncTestContext.currentBlockingQueueDetector();
    }

    /**
     * Weaves {@code Queue.peek}.
     *
     * @param receiver the queue
     * @return the head, or null
     */
    public static @Nullable Object queuePeek(Queue<Object> receiver) {
        ControlledSchedule.point();
        record(receiver, "peek", false);
        Object head = receiver.peek();
        headSeen(receiver, head);
        BlockingQueueDetector detector = queueDetector(receiver);
        if (detector != null) {
            detector.agentHeadCheck(receiver, head, true);
        }
        return received(receiver, head);
    }

    // ---- The entry and removal forms #664 left unwoven (#692). Offers publish before the
    //      structure accepts the element and takes after it let go, like offer and poll above.

    /**
     * Weaves {@code Deque.offerFirst}, an offer at one end (#692).
     *
     * @param receiver the deque
     * @param element the element added, handed to the original call unchanged
     * @return whether it was accepted
     */
    public static boolean dequeOfferFirst(Deque<Object> receiver, Object element) {
        return dequeOfferFirst(receiver, element, null);
    }

    /**
     * Weaves {@code Deque.offerFirst}, an offer at one end (#692), with the enclosing method's own monitor (#796).
     *
     * @param receiver the deque
     * @param element the element added, handed to the original call unchanged
     * @param monitor the enclosing method's own monitor, {@code this} or a static synchronized method's class, counted when this thread holds it; {@code null} for none
     * @return whether it was accepted
     */
    public static boolean dequeOfferFirst(Deque<Object> receiver, Object element,
                                          @Nullable Object monitor) {
        ControlledSchedule.point();
        record(receiver, "offerFirst", true);
        TelemetryRegistry.ownershipOffered(element, receiver, monitor);
        storingGuarded(receiver, element);
        // Numbered before it stores, like a set's add (#1955, #2102).
        elementAdding(receiver, element);
        boolean accepted = false;
        try {
            accepted = receiver.offerFirst(element);
        } finally {
            if (!accepted) { // refused, or the call threw: nothing was handed over (#742, #1418)
                TelemetryRegistry.ownershipRefused(element, receiver);
            }
        }
        return accepted;
    }

    /**
     * Weaves {@code Deque.offerLast}, an offer at one end (#692).
     *
     * @param receiver the deque
     * @param element the element added, handed to the original call unchanged
     * @return whether it was accepted
     */
    public static boolean dequeOfferLast(Deque<Object> receiver, Object element) {
        return dequeOfferLast(receiver, element, null);
    }

    /**
     * Weaves {@code Deque.offerLast}, an offer at one end (#692), with the enclosing method's own monitor (#796).
     *
     * @param receiver the deque
     * @param element the element added, handed to the original call unchanged
     * @param monitor the enclosing method's own monitor, {@code this} or a static synchronized method's class, counted when this thread holds it; {@code null} for none
     * @return whether it was accepted
     */
    public static boolean dequeOfferLast(Deque<Object> receiver, Object element,
                                         @Nullable Object monitor) {
        ControlledSchedule.point();
        record(receiver, "offerLast", true);
        TelemetryRegistry.ownershipOffered(element, receiver, monitor);
        storingGuarded(receiver, element);
        // Numbered before it stores, like a set's add (#1955, #2102).
        elementAdding(receiver, element);
        boolean accepted = false;
        try {
            accepted = receiver.offerLast(element);
        } finally {
            if (!accepted) { // refused, or the call threw: nothing was handed over (#742, #1418)
                TelemetryRegistry.ownershipRefused(element, receiver);
            }
        }
        return accepted;
    }

    /**
     * Weaves {@code Deque.addFirst}, an offer at one end (#692).
     *
     * @param receiver the deque
     * @param element the element added, handed to the original call unchanged
     */
    public static void dequeAddFirst(Deque<Object> receiver, Object element) {
        dequeAddFirst(receiver, element, null);
    }

    /**
     * Weaves {@code Deque.addFirst}, an offer at one end (#692), with the enclosing method's own monitor (#796).
     *
     * @param receiver the deque
     * @param element the element added, handed to the original call unchanged
     * @param monitor the enclosing method's own monitor, {@code this} or a static synchronized method's class, counted when this thread holds it; {@code null} for none
     */
    public static void dequeAddFirst(Deque<Object> receiver, Object element,
                                     @Nullable Object monitor) {
        ControlledSchedule.point();
        record(receiver, "addFirst", true);
        TelemetryRegistry.ownershipOffered(element, receiver, monitor);
        storingGuarded(receiver, element);
        // Numbered before it stores, like a set's add (#1955, #2102).
        elementAdding(receiver, element);
        boolean accepted = false;
        try {
            receiver.addFirst(element);
            accepted = true;
        } finally {
            if (!accepted) { // the call threw: nothing was handed over (#742)
                TelemetryRegistry.ownershipRefused(element, receiver);
            }
        }
    }

    /**
     * Weaves {@code Deque.addLast}, an offer at one end (#692).
     *
     * @param receiver the deque
     * @param element the element added, handed to the original call unchanged
     */
    public static void dequeAddLast(Deque<Object> receiver, Object element) {
        dequeAddLast(receiver, element, null);
    }

    /**
     * Weaves {@code Deque.addLast}, an offer at one end (#692), with the enclosing method's own monitor (#796).
     *
     * @param receiver the deque
     * @param element the element added, handed to the original call unchanged
     * @param monitor the enclosing method's own monitor, {@code this} or a static synchronized method's class, counted when this thread holds it; {@code null} for none
     */
    public static void dequeAddLast(Deque<Object> receiver, Object element,
                                    @Nullable Object monitor) {
        ControlledSchedule.point();
        record(receiver, "addLast", true);
        TelemetryRegistry.ownershipOffered(element, receiver, monitor);
        storingGuarded(receiver, element);
        // Numbered before it stores, like a set's add (#1955, #2102).
        elementAdding(receiver, element);
        boolean accepted = false;
        try {
            receiver.addLast(element);
            accepted = true;
        } finally {
            if (!accepted) { // the call threw: nothing was handed over (#742)
                TelemetryRegistry.ownershipRefused(element, receiver);
            }
        }
    }

    /**
     * Weaves {@code Deque.push}, an offer at one end (#692).
     *
     * @param receiver the deque
     * @param element the element added, handed to the original call unchanged
     */
    public static void dequePush(Deque<Object> receiver, Object element) {
        dequePush(receiver, element, null);
    }

    /**
     * Weaves {@code Deque.push}, an offer at one end (#692), with the enclosing method's own monitor (#796).
     *
     * @param receiver the deque
     * @param element the element added, handed to the original call unchanged
     * @param monitor the enclosing method's own monitor, {@code this} or a static synchronized method's class, counted when this thread holds it; {@code null} for none
     */
    public static void dequePush(Deque<Object> receiver, Object element,
                                 @Nullable Object monitor) {
        ControlledSchedule.point();
        record(receiver, "push", true);
        TelemetryRegistry.ownershipOffered(element, receiver, monitor);
        storingGuarded(receiver, element);
        // Numbered before it stores, like a set's add (#1955, #2102).
        elementAdding(receiver, element);
        boolean accepted = false;
        try {
            receiver.push(element);
            accepted = true;
        } finally {
            if (!accepted) { // the call threw: nothing was handed over (#742)
                TelemetryRegistry.ownershipRefused(element, receiver);
            }
        }
    }

    /**
     * Weaves {@code Deque.pollFirst}, a take like {@code poll} (#692).
     *
     * @param receiver the deque
     * @return the element taken
     */
    public static @Nullable Object dequePollFirst(Deque<Object> receiver) {
        return dequePollFirst(receiver, null);
    }

    /**
     * Weaves {@code Deque.pollFirst}, a take like {@code poll} (#692), with the enclosing method's own monitor (#796).
     *
     * @param receiver the deque
     * @param monitor the enclosing method's own monitor, {@code this} or a static synchronized method's class, counted when this thread holds it; {@code null} for none
     * @return the element taken
     */
    public static @Nullable Object dequePollFirst(Deque<Object> receiver,
                                                  @Nullable Object monitor) {
        ControlledSchedule.point();
        record(receiver, "pollFirst", true);
        Object taken = receiver.pollFirst();
        takenGuarded(receiver, taken);
        TelemetryRegistry.ownershipTaken(taken, receiver, monitor);
        return taken;
    }

    /**
     * Weaves {@code Deque.pollLast}, a take like {@code poll} (#692).
     *
     * @param receiver the deque
     * @return the element taken
     */
    public static @Nullable Object dequePollLast(Deque<Object> receiver) {
        return dequePollLast(receiver, null);
    }

    /**
     * Weaves {@code Deque.pollLast}, a take like {@code poll} (#692), with the enclosing method's own monitor (#796).
     *
     * @param receiver the deque
     * @param monitor the enclosing method's own monitor, {@code this} or a static synchronized method's class, counted when this thread holds it; {@code null} for none
     * @return the element taken
     */
    public static @Nullable Object dequePollLast(Deque<Object> receiver,
                                                 @Nullable Object monitor) {
        ControlledSchedule.point();
        record(receiver, "pollLast", true);
        Object taken = receiver.pollLast();
        takenGuarded(receiver, taken);
        TelemetryRegistry.ownershipTaken(taken, receiver, monitor);
        return taken;
    }

    /**
     * Weaves {@code Deque.removeFirst}, a take like {@code poll} (#692).
     *
     * @param receiver the deque
     * @return the element taken
     */
    public static @Nullable Object dequeRemoveFirst(Deque<Object> receiver) {
        return dequeRemoveFirst(receiver, null);
    }

    /**
     * Weaves {@code Deque.removeFirst}, a take like {@code poll} (#692), with the enclosing method's own monitor (#796).
     *
     * @param receiver the deque
     * @param monitor the enclosing method's own monitor, {@code this} or a static synchronized method's class, counted when this thread holds it; {@code null} for none
     * @return the element taken
     */
    public static @Nullable Object dequeRemoveFirst(Deque<Object> receiver,
                                                    @Nullable Object monitor) {
        ControlledSchedule.point();
        record(receiver, "removeFirst", true);
        Object taken = receiver.removeFirst();
        takenGuarded(receiver, taken);
        TelemetryRegistry.ownershipTaken(taken, receiver, monitor);
        return taken;
    }

    /**
     * Weaves {@code Deque.removeLast}, a take like {@code poll} (#692).
     *
     * @param receiver the deque
     * @return the element taken
     */
    public static @Nullable Object dequeRemoveLast(Deque<Object> receiver) {
        return dequeRemoveLast(receiver, null);
    }

    /**
     * Weaves {@code Deque.removeLast}, a take like {@code poll} (#692), with the enclosing method's own monitor (#796).
     *
     * @param receiver the deque
     * @param monitor the enclosing method's own monitor, {@code this} or a static synchronized method's class, counted when this thread holds it; {@code null} for none
     * @return the element taken
     */
    public static @Nullable Object dequeRemoveLast(Deque<Object> receiver,
                                                   @Nullable Object monitor) {
        ControlledSchedule.point();
        record(receiver, "removeLast", true);
        Object taken = receiver.removeLast();
        takenGuarded(receiver, taken);
        TelemetryRegistry.ownershipTaken(taken, receiver, monitor);
        return taken;
    }

    /**
     * Weaves {@code Deque.pop}, a take like {@code poll} (#692).
     *
     * @param receiver the deque
     * @return the element taken
     */
    public static @Nullable Object dequePop(Deque<Object> receiver) {
        return dequePop(receiver, null);
    }

    /**
     * Weaves {@code Deque.pop}, a take like {@code poll} (#692), with the enclosing method's own monitor (#796).
     *
     * @param receiver the deque
     * @param monitor the enclosing method's own monitor, {@code this} or a static synchronized method's class, counted when this thread holds it; {@code null} for none
     * @return the element taken
     */
    public static @Nullable Object dequePop(Deque<Object> receiver,
                                            @Nullable Object monitor) {
        ControlledSchedule.point();
        record(receiver, "pop", true);
        Object taken = receiver.pop();
        takenGuarded(receiver, taken);
        TelemetryRegistry.ownershipTaken(taken, receiver, monitor);
        return taken;
    }

    /**
     * Weaves {@code Queue.remove}, a take like {@code poll} (#692).
     *
     * @param receiver the queue
     * @return the element taken
     */
    public static @Nullable Object queueRemove(Queue<Object> receiver) {
        return queueRemove(receiver, null);
    }

    /**
     * Weaves {@code Queue.remove}, a take like {@code poll} (#692), with the enclosing method's own monitor (#796).
     *
     * @param receiver the queue
     * @param monitor the enclosing method's own monitor, {@code this} or a static synchronized method's class, counted when this thread holds it; {@code null} for none
     * @return the element taken
     */
    public static @Nullable Object queueRemove(Queue<Object> receiver,
                                               @Nullable Object monitor) {
        ControlledSchedule.point();
        record(receiver, "remove", true);
        BlockingQueueDetector detector = queueDetector(receiver);
        Object taken;
        try {
            taken = receiver.remove();
        } catch (NoSuchElementException empty) {
            if (detector != null) {
                detector.agentHeadTaken(receiver, null, false);
            }
            throw empty;
        }
        if (detector != null) {
            detector.agentHeadTaken(receiver, taken, false);
        }
        takenGuarded(receiver, taken);
        TelemetryRegistry.ownershipTaken(taken, receiver, monitor);
        return taken;
    }

    /**
     * Weaves {@code BlockingDeque.putFirst}, a blocking offer at one end (#692).
     *
     * @param receiver the deque
     * @param element the element added, handed to the original call unchanged
     * @throws InterruptedException if interrupted while waiting
     */
    public static void blockingDequePutFirst(BlockingDeque<Object> receiver, Object element)
            throws InterruptedException {
        ControlledSchedule.point();
        record(receiver, "putFirst", true);
        TelemetryRegistry.ownershipOffered(element, receiver);
        elementAdding(receiver, element); // a deque held as a map's value (#2102)
        boolean accepted = false;
        try {
            receiver.putFirst(element);
            accepted = true;
        } finally {
            if (!accepted) { // the call threw: nothing was handed over (#742)
                TelemetryRegistry.ownershipRefused(element, receiver);
            }
        }
    }

    /**
     * Weaves {@code BlockingDeque.putLast}, a blocking offer at one end (#692).
     *
     * @param receiver the deque
     * @param element the element added, handed to the original call unchanged
     * @throws InterruptedException if interrupted while waiting
     */
    public static void blockingDequePutLast(BlockingDeque<Object> receiver, Object element)
            throws InterruptedException {
        ControlledSchedule.point();
        record(receiver, "putLast", true);
        TelemetryRegistry.ownershipOffered(element, receiver);
        elementAdding(receiver, element); // a deque held as a map's value (#2102)
        boolean accepted = false;
        try {
            receiver.putLast(element);
            accepted = true;
        } finally {
            if (!accepted) { // the call threw: nothing was handed over (#742)
                TelemetryRegistry.ownershipRefused(element, receiver);
            }
        }
    }

    /**
     * Weaves {@code BlockingDeque.offerFirst(E, long, TimeUnit)}, a timed offer at one end (#692).
     *
     * @param receiver the deque
     * @param element the element added, handed to the original call unchanged
     * @param timeout how long to wait
     * @param unit the unit of {@code timeout}
     * @return whether it was accepted
     * @throws InterruptedException if interrupted while waiting
     */
    public static boolean blockingDequeOfferFirst(BlockingDeque<Object> receiver, Object element, long timeout,
                                   TimeUnit unit) throws InterruptedException {
        ControlledSchedule.point();
        record(receiver, "offerFirst", true);
        TelemetryRegistry.ownershipOffered(element, receiver);
        elementAdding(receiver, element); // a deque held as a map's value (#2102)
        boolean accepted = false;
        try {
            accepted = receiver.offerFirst(element, timeout, unit);
        } finally {
            if (!accepted) { // refused, or the call threw: nothing was handed over (#742)
                TelemetryRegistry.ownershipRefused(element, receiver);
            }
        }
        return accepted;
    }

    /**
     * Weaves {@code BlockingDeque.offerLast(E, long, TimeUnit)}, a timed offer at one end (#692).
     *
     * @param receiver the deque
     * @param element the element added, handed to the original call unchanged
     * @param timeout how long to wait
     * @param unit the unit of {@code timeout}
     * @return whether it was accepted
     * @throws InterruptedException if interrupted while waiting
     */
    public static boolean blockingDequeOfferLast(BlockingDeque<Object> receiver, Object element, long timeout,
                                   TimeUnit unit) throws InterruptedException {
        ControlledSchedule.point();
        record(receiver, "offerLast", true);
        TelemetryRegistry.ownershipOffered(element, receiver);
        elementAdding(receiver, element); // a deque held as a map's value (#2102)
        boolean accepted = false;
        try {
            accepted = receiver.offerLast(element, timeout, unit);
        } finally {
            if (!accepted) { // refused, or the call threw: nothing was handed over (#742)
                TelemetryRegistry.ownershipRefused(element, receiver);
            }
        }
        return accepted;
    }

    /**
     * Weaves {@code BlockingDeque.takeFirst}, a blocking take at one end (#692).
     *
     * @param receiver the deque
     * @return the element taken
     * @throws InterruptedException if interrupted while waiting
     */
    public static Object blockingDequeTakeFirst(BlockingDeque<Object> receiver) throws InterruptedException {
        ControlledSchedule.point();
        record(receiver, "takeFirst", true);
        Object taken = receiver.takeFirst();
        TelemetryRegistry.ownershipTaken(taken, receiver);
        return taken;
    }

    /**
     * Weaves {@code BlockingDeque.takeLast}, a blocking take at one end (#692).
     *
     * @param receiver the deque
     * @return the element taken
     * @throws InterruptedException if interrupted while waiting
     */
    public static Object blockingDequeTakeLast(BlockingDeque<Object> receiver) throws InterruptedException {
        ControlledSchedule.point();
        record(receiver, "takeLast", true);
        Object taken = receiver.takeLast();
        TelemetryRegistry.ownershipTaken(taken, receiver);
        return taken;
    }

    /**
     * Weaves {@code BlockingDeque.pollFirst(long, TimeUnit)}, a timed take at one end (#692).
     *
     * @param receiver the deque
     * @param timeout how long to wait
     * @param unit the unit of {@code timeout}
     * @return the element taken, or null
     * @throws InterruptedException if interrupted while waiting
     */
    public static @Nullable Object blockingDequePollFirst(BlockingDeque<Object> receiver, long timeout,
                                   TimeUnit unit) throws InterruptedException {
        ControlledSchedule.point();
        record(receiver, "pollFirst", true);
        Object taken = receiver.pollFirst(timeout, unit);
        TelemetryRegistry.ownershipTaken(taken, receiver);
        return taken;
    }

    /**
     * Weaves {@code BlockingDeque.pollLast(long, TimeUnit)}, a timed take at one end (#692).
     *
     * @param receiver the deque
     * @param timeout how long to wait
     * @param unit the unit of {@code timeout}
     * @return the element taken, or null
     * @throws InterruptedException if interrupted while waiting
     */
    public static @Nullable Object blockingDequePollLast(BlockingDeque<Object> receiver, long timeout,
                                   TimeUnit unit) throws InterruptedException {
        ControlledSchedule.point();
        record(receiver, "pollLast", true);
        Object taken = receiver.pollLast(timeout, unit);
        TelemetryRegistry.ownershipTaken(taken, receiver);
        return taken;
    }
}
