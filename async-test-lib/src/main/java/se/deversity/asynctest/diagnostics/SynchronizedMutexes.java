package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.Map;

/**
 * Reads the monitor a {@code Collections.synchronized*} collection locks on (#996).
 *
 * <p>A wrapper locks on its private {@code mutex}: itself for a plain {@code synchronizedSet}, the
 * map for one of a synchronized map's views, the parent list for a {@code subList}. Iterating it
 * safely means holding that monitor, so judging an iteration against the wrapper itself reported a
 * view guarded by its map, which is why a set the run did not see being made used to be skipped.
 * The field is in {@code java.util}, which the agent opens to this library under collection
 * weaving; without the agent, or before it attached, the mutex is {@code null} and callers keep
 * their old rule. The handle is looked up again until it can be used, since the agent may attach
 * after this class was first asked. {@code JdkSynchronizedWrapperShapeCanaryTest} fails the build on
 * a JDK that moves the field.
 *
 * <p>A {@code synchronizedMap} is not a collection and holds its own {@code mutex}, next to the
 * backing map {@code m}, which the lost-member check reads to decide whether a {@code get} on it
 * has effects (#2103).
 */
final class SynchronizedMutexes {

    /** The class every synchronized collection wrapper extends. */
    static final String WRAPPER_CLASS = "java.util.Collections$SynchronizedCollection";

    /** Its field holding the monitor every method synchronizes on. */
    static final String MUTEX_FIELD = "mutex";

    /** The class every synchronized map wrapper extends, the sorted and navigable ones included. */
    static final String MAP_WRAPPER_CLASS = "java.util.Collections$SynchronizedMap";

    /** Its field holding the backing map. */
    static final String BACKING_MAP_FIELD = "m";

    /** The map wrapper class, which needs no opened package to load and test against. */
    private static final @Nullable Class<?> MAP_WRAPPER = loadOrNull(MAP_WRAPPER_CLASS);

    private static volatile @Nullable Field mutex;
    private static volatile @Nullable Field mapMutex;
    private static volatile @Nullable Field backingMap;

    private SynchronizedMutexes() {
    }

    /**
     * {@return the monitor {@code collection} synchronizes on, or {@code null} when it is not a
     * synchronized collection wrapper or the field cannot be read}
     *
     * @param collection a collection the caller already knows is a {@code Collections$Synchronized*}
     */
    static @Nullable Object mutexOf(Object collection) {
        return read(field(), collection);
    }

    /**
     * {@return whether {@code map} is a {@code Collections.synchronizedMap} wrapper} A class test,
     * so a map that is not one never reaches the reflective reads.
     *
     * @param map any map
     */
    static boolean isMapWrapper(Map<?, ?> map) {
        return MAP_WRAPPER != null && MAP_WRAPPER.isInstance(map);
    }

    private static @Nullable Class<?> loadOrNull(String name) {
        try {
            return Class.forName(name);
        } catch (ClassNotFoundException | LinkageError e) { // NOPMD - a JDK without it follows no wrapper
            return null;
        }
    }

    /**
     * {@return the monitor {@code map} synchronizes on, or {@code null} when it is not a
     * {@code Collections.synchronizedMap} wrapper or the field cannot be read}
     *
     * @param map any map
     */
    static @Nullable Object mapMutexOf(Map<?, ?> map) {
        Field usable = mapMutex;
        if (usable == null) {
            usable = field(MAP_WRAPPER_CLASS, MUTEX_FIELD);
            mapMutex = usable;
        }
        return read(usable, map);
    }

    /**
     * {@return the map {@code map} wraps, or {@code null} when it is not a
     * {@code Collections.synchronizedMap} wrapper or the field cannot be read}
     *
     * @param map any map
     */
    static @Nullable Map<?, ?> backingMapOf(Map<?, ?> map) {
        Field usable = backingMap;
        if (usable == null) {
            usable = field(MAP_WRAPPER_CLASS, BACKING_MAP_FIELD);
            backingMap = usable;
        }
        // NOPMD below: null says "not a wrapper, or unreadable"; an empty map would say "a wrapper over one".
        return read(usable, map) instanceof Map<?, ?> backing ? backing : null; // NOPMD ReturnEmptyCollectionRatherThanNull
    }

    private static @Nullable Object read(@Nullable Field usable, Object owner) {
        if (usable == null || !usable.getDeclaringClass().isInstance(owner)) {
            return null;
        }
        try {
            return usable.get(owner);
        } catch (ReflectiveOperationException | RuntimeException e) { // NOPMD - unreadable keeps the old rule
            return null;
        }
    }

    /** {@return the field, made accessible now if {@code java.util} has been opened since the last ask} */
    private static @Nullable Field field() {
        Field known = mutex;
        if (known != null) {
            return known;
        }
        Field field = field(WRAPPER_CLASS, MUTEX_FIELD);
        mutex = field;
        return field;
    }

    /** {@return {@code owner}'s field {@code name}, or {@code null} while {@code java.util} is closed to this library} */
    private static @Nullable Field field(String owner, String name) {
        try {
            Field field = Class.forName(owner).getDeclaredField(name);
            return field.trySetAccessible() ? field : null;
        } catch (ReflectiveOperationException | RuntimeException e) { // NOPMD - a closed package is the usual case
            return null;
        }
    }
}
