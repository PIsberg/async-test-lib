package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.Collections;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The per-instance scaffolding of a detector that tracks state for each object it is told about,
 * written once (#918).
 *
 * <p>Most detectors carried their own copy: an identity-keyed map, a record path that looks the
 * instance up and registers it on first sight, a label for an object the test gave no name. The
 * copies were where defects kept recurring. #564 replaced identity-hash keys that merged two
 * objects one map at a time, and a get, null check, put on a record path handed two racing
 * threads two states and lost one thread's events. Here the lookup is a {@code get} with the
 * thread's reused {@link IdentityKey#lookup} key, which allocates nothing on the common path
 * (#812), and the first sighting is one {@code computeIfAbsent}, so racing threads get one state.
 *
 * <p><strong>Weak keys.</strong> The map holds each instance through an {@link IdentityKey.Weak},
 * so a detector does not keep alive an object the code under test dropped. Once the instance is
 * collected its key equals only itself and its state is final; the state stays, and so does any
 * finding it already latched, unless {@link #keepsAfterCollection} says it holds nothing to report,
 * which by default it never does (#1595). What is released is the object, never the evidence. An unnamed instance's label is kept by {@link UnnamedLabels}, which keys it
 * weakly too (#929). A state that holds its instance, because analysis reads it back, keeps it
 * alive regardless; the subclass's test then has no retention test to pass.
 *
 * <p>Subclasses stay in this package; the class is not API.
 *
 * @param <S> the state kept per tracked instance
 */
abstract class AbstractInstanceDetector<S> {

    /**
     * Test-only seam: runs on the registering thread right after a first sighting has published
     * its state, before the record path that registered it writes anything more (#1215).
     *
     * <p>A state built by a factory lambda at the record site cannot be made without running that
     * record path, so a test analyses from here instead, inside the window another thread's
     * analysis can hit. Unset, it costs one volatile read per registration and nothing on the
     * {@code get} path of {@code stateFor}.
     */
    private static volatile @Nullable Consumer<AbstractInstanceDetector<?>> testHookAfterRegister;

    /** Labels for objects the test gave no name, numbered per kind within this detector (#860). */
    private final UnnamedLabels unnamedLabels = new UnnamedLabels();

    /** Per-instance state, keyed weakly by identity; see the class javadoc. */
    private final ConcurrentMap<Object, S> states = new ConcurrentHashMap<>();

    /** Where the keys of {@link #states} are enqueued once their instance is collected (#1595). */
    private final java.lang.ref.ReferenceQueue<Object> collected = new java.lang.ref.ReferenceQueue<>();

    /** States let go because their instance was collected with nothing to report (#1595). */
    private final java.util.concurrent.atomic.AtomicLong released = new java.util.concurrent.atomic.AtomicLong();

    /**
     * {@return the state for {@code instance}, registered on first sight}
     *
     * <p>An unnamed instance is labelled by its class's simple name.
     *
     * @param instance the tracked object; callers skip {@code null} before they get here
     * @param name     the test's label for it, or {@code null} for one of its kind
     */
    final S stateFor(Object instance, @Nullable String name) {
        S state = states.get(IdentityKey.lookup(instance));
        return state != null ? state : register(instance, name, null, null);
    }

    /**
     * {@return the state for {@code instance}, registered on first sight}
     *
     * @param instance the tracked object; callers skip {@code null} before they get here
     * @param name     the test's label for it, or {@code null} for one of its kind
     * @param kind     what an unnamed instance is labelled as, such as {@code "executor"}
     */
    final S stateFor(Object instance, @Nullable String name, String kind) {
        S state = states.get(IdentityKey.lookup(instance));
        return state != null ? state : register(instance, name, kind, null);
    }

    /**
     * {@return the state for {@code instance}, registered on first sight with {@code factory}}
     *
     * <p>For a registration path whose state needs more than a label, such as a capacity the
     * caller declares. The factory, usually a capturing lambda, is allocated on every call, so
     * this belongs on a path called once per instance, not on a record path.
     *
     * @param instance the tracked object; callers skip {@code null} before they get here
     * @param name     the test's label for it, or {@code null} for one of its kind
     * @param kind     what an unnamed instance is labelled as
     * @param factory  builds the state from the label; called at most once per instance
     */
    final S stateFor(Object instance, @Nullable String name, String kind, Function<String, ? extends S> factory) {
        S state = states.get(IdentityKey.lookup(instance));
        return state != null ? state : register(instance, name, kind, factory);
    }

    /**
     * {@return the state for {@code instance}, or {@code null} when it was never registered}
     *
     * <p>For a record path that only counts against an instance the test registered first.
     *
     * @param instance the object to look up; callers skip {@code null} before they get here
     */
    final @Nullable S trackedState(Object instance) {
        return states.get(IdentityKey.lookup(instance));
    }

    /**
     * States with something to close at the next round start, queued by their first use in the round. A
     * round start stops every worker, and one that walked every state cost the square of the run's
     * length on a body that makes collections (#1658). Held weakly: {@link #states} keeps a state that
     * matters, and one let go in {@link #releaseCollected} must not live on here.
     */
    private final java.util.Queue<java.lang.ref.WeakReference<S>> used = new java.util.concurrent.ConcurrentLinkedQueue<>();

    /** Counts the {@link #closeRound} calls, from 1, so a state never used is in no round. */
    private final java.util.concurrent.atomic.AtomicInteger roundInProgress =
            new java.util.concurrent.atomic.AtomicInteger(1);

    /**
     * {@return the number of the round in progress} A state keeps the number of the round that last used
     * it, and a use that finds another one there stores this and calls {@link #usedThisRound}. It asks
     * <em>after</em> it wrote what the round must close: a use that a round start overlaps is then
     * closed by it, or is the first of the next round.
     */
    final int roundInProgress() {
        return roundInProgress.get();
    }

    /** Queues {@code state}, which the round in progress has not used before, for the next {@link #closeRound}. */
    final void usedThisRound(S state) {
        used.add(new java.lang.ref.WeakReference<>(state));
    }

    /**
     * Starts the next round, closes the last one for each state used in it, and leaves the others alone.
     *
     * @param close clears what the round left in a state
     */
    final void closeRound(Consumer<? super S> close) {
        // Counted before the round changes: a thread a test left running may go on queueing, and a state
        // it queues for the new round must wait for that round's close.
        int queued = used.size();
        roundInProgress.incrementAndGet();
        for (int left = queued; left > 0; left--) {
            java.lang.ref.WeakReference<S> next = used.poll();
            S state = next == null ? null : next.get();
            if (state != null) {
                close.accept(state);
            }
        }
    }

    /** Forgets every registered state, for a detector's {@code reset()}. */
    final void clearStates() {
        states.clear();
        used.clear();
        released.set(0);
    }

    /**
     * {@return whether the state of an instance that has been collected is still worth keeping}
     *
     * <p>A collected instance records nothing more, so its state is final. Kept by default: what is
     * released is the object, never the evidence. A detector whose report would say nothing about
     * a state, such as one only one thread ever touched, overrides this so that a body making and
     * dropping many such objects does not keep a state for each one until the run ends (#1595).
     *
     * @param state the final state of a collected instance
     */
    boolean keepsAfterCollection(S state) {
        return true;
    }

    /** {@return how many states were let go because {@link #keepsAfterCollection} said nothing was left in them} */
    final long releasedStates() {
        return released.get();
    }

    /** Lets go of the states of collected instances that hold nothing to report. */
    private void releaseCollected() {
        for (java.lang.ref.Reference<?> gone = collected.poll(); gone != null; gone = collected.poll()) {
            S state = states.get(gone);
            if (state != null && !keepsAfterCollection(state) && states.remove(gone, state)) {
                released.incrementAndGet();
            }
        }
    }

    private S register(Object instance, @Nullable String name, @Nullable String kind,
            @Nullable Function<String, ? extends S> factory) {
        // Only at a first sighting, so the get on the record path stays free (#812).
        releaseCollected();
        // The label, and the weak key, are built only when the instance is first seen.
        S state = states.computeIfAbsent(new IdentityKey.Weak(instance, collected), key -> {
            String label = label(instance, name, kind);
            return factory != null ? factory.apply(label) : newState(instance, label);
        });
        Consumer<AbstractInstanceDetector<?>> hook = testHookAfterRegister;
        if (hook != null) {
            hook.accept(this);
        }
        return state;
    }

    /**
     * Test-only: installs, or with {@code null} removes, the hook {@link #register} calls after
     * publishing a state. Package-private and not API; a test outside the package sets it
     * reflectively and must remove it in a {@code finally}.
     *
     * @param hook called with the detector that registered a state, or {@code null}
     */
    static void setTestHookAfterRegister(@Nullable Consumer<AbstractInstanceDetector<?>> hook) {
        testHookAfterRegister = hook;
    }

    /**
     * {@return a fresh state for an instance seen for the first time}
     *
     * <p>Called by the {@code stateFor} overloads without a factory. A detector whose state
     * always needs more than the instance and its label registers through the factory overload
     * and does not override this.
     *
     * @param instance the instance, for a subclass that reads something from it once
     * @param label    the test's name for it, or a label of its kind
     * @throws UnsupportedOperationException unless overridden
     */
    S newState(Object instance, String label) {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " registers its states through a factory");
    }

    /** {@return every state registered so far, as a live read-only view} */
    final Collection<S> states() {
        return Collections.unmodifiableCollection(states.values());
    }

    private String label(Object instance, @Nullable String name, @Nullable String kind) {
        if (name != null) return name;
        return unnamedLabels.of(instance, kind != null ? kind : instance.getClass().getSimpleName());
    }
}
