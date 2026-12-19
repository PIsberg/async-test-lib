package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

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
 * <p>Read by reflection, and only for an access that would otherwise be reported or an object a woven
 * {@code borrowObject} override returned (#2217). No lock is taken:
 * 2.13 holds a wrapper's monitor for the whole of a return, factory callbacks included, and
 * {@code getState()} wants that monitor, so a caller inside a method of the object that a callback
 * also locks would deadlock with it. The state is read from its field instead. On a module path the
 * agent opens the pool's package to the library (#2211). A pool that still cannot be read, one whose
 * release renamed a table for instance, has confirmed nothing, so nothing is reported, and for a use
 * after a return the run says so once.
 */
final class PoolLeases {

    private static final String ALL_OBJECTS = "allObjects";

    /** The states of an object the pool has back and can lend next, as {@code PooledObjectState} names them. */
    private static final Set<String> BACK = Set.of("IDLE", "RETURNING", "EVICTION", "EVICTION_RETURN_TO_HEAD",
            "VALIDATION", "VALIDATION_RETURN_TO_HEAD");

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

    /** {@code getObject()} and the {@code state} field of one wrapper class. */
    private record Wrapper(Method object, Field state) {
    }

    private static final ClassValue<Optional<Wrapper>> WRAPPERS = new ClassValue<>() {
        @Override
        protected Optional<Wrapper> computeValue(Class<?> type) {
            Field state = null;
            for (Class<?> c = type; c != null; c = c.getSuperclass()) {
                try {
                    state = c.getDeclaredField("state"); // the topmost: a user's subclass may have its own
                } catch (NoSuchFieldException inASuperclass) { // NOPMD EmptyCatchBlock - looked for one class up
                } catch (LinkageError unreadable) { // NOPMD - a field type that is missing
                    return Optional.empty();
                }
            }
            if (state == null) {
                return Optional.empty(); // a keyed pool's queue
            }
            try {
                state.setAccessible(true);
                Method object = type.getMethod("getObject");
                object.setAccessible(true);
                return Optional.of(new Wrapper(object, state));
            } catch (NoSuchMethodException | RuntimeException | LinkageError unreadable) { // NOPMD - not a wrapper, or a closed module
                return Optional.empty();
            }
        }
    };

    private PoolLeases() {
    }

    /** What a pool said about one object. */
    enum Answer {
        /** It has the object back: idle, or on its way there. */
        BACK,
        /** The object is on loan, or the pool destroyed or never owned it, so no next borrower can get it. */
        NOT_BACK,
        /** It could not be asked: a module closed to the library, or a pool without the tables it knows. */
        UNREADABLE
    }

    /**
     * {@return what {@code pool} says about {@code pooled}} {@link Answer#NOT_BACK} as well for what is
     * no pool the library trusts.
     *
     * @param pool   the pool that lent it; {@code null} when that is no longer known
     * @param pooled the object, by identity
     */
    static Answer ask(@Nullable Object pool, Object pooled) {
        if (pool == null || !HappensBefore.lendsAsAPool(pool)) {
            return Answer.NOT_BACK;
        }
        try {
            Object state = stateIn(entries(pool), pooled);
            return state != null && BACK.contains(state.toString()) ? Answer.BACK : Answer.NOT_BACK;
        } catch (ReflectiveOperationException unreadable) { // NOPMD - a pool that cannot answer confirms nothing
            return Answer.UNREADABLE;
        } catch (RuntimeException changing) { // NOPMD AvoidCatchingGenericException - its list changed under the copy, this once
            return Answer.NOT_BACK;
        }
    }

    /** {@code getBorrowedCount()} of each pool class that has one: the soft reference pool has none. */
    private static final ClassValue<Optional<MethodHandle>> LOANS = new ClassValue<>() {
        @Override
        protected Optional<MethodHandle> computeValue(Class<?> type) {
            try {
                return Optional.of(MethodHandles.publicLookup().unreflect(type.getMethod("getBorrowedCount"))
                        .asType(MethodType.methodType(long.class, Object.class)));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError none) { // NOPMD - a pool that does not count
                return Optional.empty();
            }
        }
    };

    /** {@return how many loans {@code pool} says it has made, or -1 when it does not say} (#2217 review) */
    static long loansMade(Object pool) {
        Optional<MethodHandle> count = LOANS.get(pool.getClass());
        try {
            return count.isPresent() ? (long) count.get().invokeExact(pool) : -1;
        } catch (Throwable unreadable) { // NOPMD AvoidCatchingThrowable - no answer
            return -1;
        }
    }

    /**
     * {@return whether {@code pool} may have lent {@code pooled} since it had made {@code loansBefore} loans}
     * {@code false} when it has made none since, or owns no such object or has it back (#2217). {@code true}
     * when it cannot be asked, and when it lent something meanwhile and has the object on loan from before:
     * both can only withhold a finding. A soft reference pool does not count its loans, and its list is copied
     * without the pool's lock, so it is asked once more before its "no" is taken.
     *
     * @param pool        the pool it was borrowed from
     * @param pooled      the object, by identity
     * @param loansBefore what {@link #loansMade} said before the borrow
     */
    static boolean mayHaveLent(Object pool, Object pooled, long loansBefore) {
        if (loansBefore >= 0 && loansMade(pool) == loansBefore) {
            return false;
        }
        try {
            Object state = stateIn(entries(pool), pooled);
            if (state == null && loansBefore < 0) {
                state = stateIn(entries(pool), pooled);
            }
            return state != null && !BACK.contains(state.toString());
        } catch (ReflectiveOperationException | RuntimeException unreadable) { // NOPMD AvoidCatchingGenericException - no answer
            return true;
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
                return wrapper.get().state().get(entry);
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
