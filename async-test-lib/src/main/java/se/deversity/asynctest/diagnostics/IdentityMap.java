package se.deversity.asynctest.diagnostics;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Function;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;

/**
 * A map whose keys are objects of the program, told apart by reference.
 *
 * <p>A latch, a pool, a thread factory or a thread may have a {@code hashCode} and an {@code equals} of its own: two thread
 * factories that are equal records are still two. A {@code ConcurrentHashMap} would keep them as one, and run the
 * program's code where the program did not call it (#2295). This one asks for neither: it keys by {@link IdentityKey}.
 *
 * <p>It has the interface of the map it stands in for and holds its keys strongly, as a detector's state is released with
 * the run. {@link WeakInstances} is for state that outlives one. {@code java.util.IdentityHashMap} would do for one thread.
 *
 * @param <K> compared by reference, never {@code null}
 * @param <V> what is kept for each
 * @since 1.18.0
 */
@API(status = Status.INTERNAL)
public final class IdentityMap<K, V> extends AbstractMap<K, V> {

    private final Map<IdentityKey, V> states;

    /** One that several threads may use at once, and that is walked in no order. */
    public IdentityMap() {
        this(new ConcurrentHashMap<>());
    }

    private IdentityMap(Map<IdentityKey, V> states) {
        super();
        this.states = states;
    }

    /** {@return one for a single thread, walked in the order the keys were first put} */
    static <K, V> Map<K, V> inOrder() {
        return new IdentityMap<>(new LinkedHashMap<>());
    }

    /** {@return a set that tells its elements apart by reference, for several threads at once} */
    static <E> Set<E> newKeySet() {
        return Collections.newSetFromMap(new IdentityMap<>());
    }

    /**
     * {@return a copy of {@code map} that nobody changes, in the order {@code map} is walked in}
     *
     * @param <K> what it is keyed by
     * @param <V> what it holds for each
     * @param map copied without a call of a key's {@code hashCode}
     */
    static <K, V> Map<K, V> copyOf(Map<? extends K, ? extends V> map) {
        Map<K, V> copy = inOrder();
        map.forEach(copy::put);
        return Collections.unmodifiableMap(copy);
    }

    /**
     * {@return a copy of {@code set} that nobody changes, as {@link #copyOf(Map)}}
     *
     * @param <E> what it holds
     * @param set copied without a call of an element's {@code hashCode}
     */
    static <E> Set<E> copyOf(Set<? extends E> set) {
        Set<E> copy = Collections.newSetFromMap(inOrder());
        copy.addAll(set);
        return Collections.unmodifiableSet(copy);
    }

    @Override
    public @Nullable V get(Object key) {
        return states.get(new IdentityKey(key));
    }

    @Override
    public boolean containsKey(Object key) {
        return states.containsKey(new IdentityKey(key));
    }

    @Override
    public @Nullable V put(K key, V value) {
        return states.put(new IdentityKey(key), value);
    }

    @Override
    public @Nullable V putIfAbsent(K key, V value) {
        return states.putIfAbsent(new IdentityKey(key), value);
    }

    @Override
    public V computeIfAbsent(K key, Function<? super K, ? extends V> fresh) {
        return states.computeIfAbsent(new IdentityKey(key), same -> fresh.apply(key));
    }

    @Override
    public @Nullable V computeIfPresent(K key, BiFunction<? super K, ? super V, ? extends @Nullable V> next) {
        return states.computeIfPresent(new IdentityKey(key), (same, value) -> next.apply(key, value));
    }

    @Override
    public @Nullable V compute(K key, BiFunction<? super K, ? super @Nullable V, ? extends @Nullable V> next) {
        return states.compute(new IdentityKey(key), (same, value) -> next.apply(key, value));
    }

    @Override
    public @Nullable V merge(K key, V value, BiFunction<? super V, ? super V, ? extends @Nullable V> join) {
        return states.merge(new IdentityKey(key), value, join);
    }

    @Override
    public @Nullable V remove(Object key) {
        return states.remove(new IdentityKey(key));
    }

    @Override
    public boolean remove(Object key, Object value) {
        return states.remove(new IdentityKey(key), value);
    }

    @Override
    public int size() {
        return states.size();
    }

    @Override
    public void clear() {
        states.clear();
    }

    /** {@return the entries there are, a live view as the one of the map it stands in for} */
    @Override
    public Set<Entry<K, V>> entrySet() {
        return new AbstractSet<>() {
            @Override
            public Iterator<Entry<K, V>> iterator() {
                Iterator<Entry<IdentityKey, V>> all = states.entrySet().iterator();
                return new Iterator<>() {
                    @Override
                    public boolean hasNext() {
                        return all.hasNext();
                    }

                    @Override
                    @SuppressWarnings("unchecked") // only a K is ever put
                    public Entry<K, V> next() {
                        Entry<IdentityKey, V> entry = all.next();
                        return new SimpleImmutableEntry<>((K) entry.getKey().referent(), entry.getValue());
                    }

                    @Override
                    public void remove() {
                        all.remove();
                    }
                };
            }

            @Override
            public int size() {
                return states.size();
            }
        };
    }
}
