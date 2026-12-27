package se.deversity.asynctest.diagnostics;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BinaryOperator;
import java.util.function.Supplier;

/**
 * State kept per object, by reference and not by {@code equals}, which keeps no object alive.
 *
 * <p>For state outside a detector; a detector has {@link AbstractInstanceDetector}. Two objects that share an
 * identity hash stay two, see {@link IdentityKey}, and an object's {@code hashCode} is never called. A value
 * that refers to its object strongly would keep both.
 *
 * @param <V> the state of one object
 * @since 1.17.0
 */
@API(status = Status.INTERNAL)
public final class WeakInstances<V> {

    /** Keyed by {@link IdentityKey.Weak}, looked up with a strong {@link IdentityKey}. */
    private final Map<Object, V> states = new ConcurrentHashMap<>();
    private final ReferenceQueue<Object> collected = new ReferenceQueue<>();

    /**
     * {@return the state of {@code instance}, {@code null} when it has none} Drops the state of objects that were
     * collected first: a map that is read for long after its last change would keep them.
     *
     * @param instance compared by reference
     */
    public @Nullable V get(Object instance) {
        dropCollected();
        return states.get(new IdentityKey(instance)); // not the thread's lookup key, which would keep it alive
    }

    /**
     * {@return the state of {@code instance}, made by {@code fresh} when it has none}
     *
     * @param instance compared by reference
     * @param fresh    called at most once, and must not use this map
     */
    public V computeIfAbsent(Object instance, Supplier<? extends V> fresh) {
        V state = get(instance);
        if (state != null) {
            return state;
        }
        return states.computeIfAbsent(new IdentityKey.Weak(instance, collected), key -> fresh.get());
    }

    /**
     * Gives {@code instance} a state in place of the one it has, if any. Drops the state of objects that were
     * collected first.
     *
     * @param instance compared by reference
     * @param state    its new state
     * @return the one it had, {@code null} for none
     */
    public @Nullable V put(Object instance, V state) {
        dropCollected();
        return states.put(new IdentityKey.Weak(instance, collected), state);
    }

    /**
     * Gives {@code instance} a state unless it has one. Drops the state of objects that were collected first.
     *
     * @param instance compared by reference
     * @param state    its state if it has none
     * @return the one it has already, {@code null} for none
     */
    public @Nullable V putIfAbsent(Object instance, V state) {
        V had = get(instance);
        return had != null ? had : states.putIfAbsent(new IdentityKey.Weak(instance, collected), state);
    }

    /**
     * Forgets the state of {@code instance}.
     *
     * @param instance compared by reference
     * @return what it was, {@code null} when it had none
     */
    public @Nullable V remove(Object instance) {
        return states.remove(new IdentityKey(instance));
    }

    /**
     * Forgets the state of {@code instance} if it is {@code state}.
     *
     * @param instance compared by reference
     * @param state    the state it is expected to have
     * @return whether it had that state
     */
    public boolean remove(Object instance, V state) {
        return states.remove(new IdentityKey(instance), state);
    }

    /**
     * Gives {@code instance} {@code state}, or what {@code join} makes of the one it has and {@code state}. Drops the
     * state of objects that were collected first.
     *
     * @param instance compared by reference
     * @param state    its state if it has none
     * @param join     given the state it has and {@code state}; must not use this map
     */
    public void merge(Object instance, V state, BinaryOperator<V> join) {
        dropCollected();
        states.merge(new IdentityKey.Weak(instance, collected), state, join);
    }

    /** {@return the objects that have a state and are not collected, as they are now} */
    public List<Object> instances() {
        dropCollected();
        List<Object> live = new ArrayList<>();
        for (Object key : states.keySet()) {
            Object instance = ((IdentityKey.Weak) key).get();
            if (instance != null) {
                live.add(instance);
            }
        }
        return live;
    }

    /** {@return whether no object has a state} */
    public boolean isEmpty() {
        return states.isEmpty();
    }

    private void dropCollected() {
        for (Reference<?> gone = collected.poll(); gone != null; gone = collected.poll()) {
            states.remove(gone);
        }
    }

    /** {@return the states there are now, a live view} */
    public Collection<V> values() {
        return states.values();
    }

    /** Forgets every state. */
    public void clear() {
        states.clear();
    }
}
