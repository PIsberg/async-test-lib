package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Asks a commons-pool2 pool whether an object it lent is back (#2207 review).
 *
 * <p>The agent sees the borrows and returns made at woven call sites on a run's threads. One made
 * through {@code pool::borrowObject}, by a class outside {@code includes=} or on a thread of no run is
 * missed, and the object then looks idle while its next borrower rightly uses it. The pool itself
 * knows: each of the three keeps a table of every object it owns, with its state. Those tables are
 * private, under names that have not changed from commons-pool2 2.5 to 2.13
 * ({@code allObjects}, a keyed pool's {@code poolMap} of them, {@code allReferences}).
 *
 * <p>Read by reflection, and only for an access that would otherwise be reported. A pool that cannot
 * be read, in a module that is not open for one, has confirmed nothing, so nothing is reported.
 */
final class PoolLeases {

    private static final String ALL_OBJECTS = "allObjects";

    /** The table each trusted pool class declares, by the tail of the class's name. */
    private static final Map<String, String> TABLES = Map.of(
            "GenericObjectPool", ALL_OBJECTS,
            "GenericKeyedObjectPool", "poolMap",
            "SoftReferenceObjectPool", "allReferences");

    /** Per pool class, and per class of a keyed pool's queues, the field holding the wrappers. */
    private static final ClassValue<Optional<Field>> TABLE = new ClassValue<>() {
        @Override
        protected Optional<Field> computeValue(Class<?> type) {
            for (Class<?> c = type; c != null; c = c.getSuperclass()) {
                String table = HappensBefore.isPoolClassName(c.getName())
                        ? TABLES.get(c.getSimpleName()) : ALL_OBJECTS;
                try {
                    Field field = c.getDeclaredField(table);
                    field.setAccessible(true);
                    return Optional.of(field);
                } catch (NoSuchFieldException inASuperclass) { // NOPMD EmptyCatchBlock - looked for one class up
                } catch (RuntimeException | LinkageError closed) { // NOPMD - a module not open to us
                    return Optional.empty();
                }
            }
            return Optional.empty();
        }
    };

    /** {@code getObject()} and {@code getState()} of one wrapper class. */
    private record Wrapper(Method object, Method state) {
    }

    private static final ClassValue<Optional<Wrapper>> WRAPPERS = new ClassValue<>() {
        @Override
        protected Optional<Wrapper> computeValue(Class<?> type) {
            try {
                return Optional.of(new Wrapper(type.getMethod("getObject"), type.getMethod("getState")));
            } catch (NoSuchMethodException | RuntimeException | LinkageError notAWrapper) { // NOPMD - a keyed pool's queue
                return Optional.empty();
            }
        }
    };

    private PoolLeases() {
    }

    /**
     * {@return whether {@code pool} says nobody has {@code pooled} on loan}: it is idle, or the pool
     * destroyed it when it came back. {@code false} as well when the pool cannot be asked.
     *
     * @param pool   the pool that lent it; {@code null} when that is no longer known
     * @param pooled the object, by identity
     */
    static boolean isBack(@Nullable Object pool, Object pooled) {
        if (pool == null || !HappensBefore.lendsAsAPool(pool)) {
            return false;
        }
        try {
            Object state = stateIn(entries(pool), pooled);
            return state == null || !"ALLOCATED".equals(state.toString());
        } catch (ReflectiveOperationException | RuntimeException unreadable) { // NOPMD AvoidCatchingGenericException - a pool that cannot answer confirms nothing
            return false;
        }
    }

    /** {@return the pool's state for {@code pooled}, or {@code null} when none of {@code entries} wraps it} */
    @SuppressWarnings("ReferenceEquality") // the pooled object, by identity
    private static @Nullable Object stateIn(Collection<?> entries, Object pooled) throws ReflectiveOperationException {
        for (Object entry : entries) {
            Optional<Wrapper> wrapper = WRAPPERS.get(entry.getClass());
            if (wrapper.isEmpty()) {
                Object nested = stateIn(entries(entry), pooled); // one key's queue, in a keyed pool
                if (nested != null) {
                    return nested;
                }
            } else if (wrapper.get().object().invoke(entry) == pooled) { // NOPMD CompareObjectsWithEquals - identity
                return wrapper.get().state().invoke(entry);
            }
        }
        return null;
    }

    private static Collection<?> entries(Object holder) throws ReflectiveOperationException {
        Field table = TABLE.get(holder.getClass()).orElseThrow(NoSuchFieldException::new);
        Object value = table.get(holder);
        if (value instanceof Map<?, ?> map) {
            return map.values();
        }
        if (value instanceof List<?> list) {
            return List.copyOf(list); // the soft reference pool's, guarded by a lock we do not take
        }
        throw new NoSuchFieldException(table.getName());
    }
}
