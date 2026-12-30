package se.deversity.asynctest;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.diagnostics.AtomicMapUpdateTokens;
import se.deversity.asynctest.diagnostics.ConcurrentMapBlockingComputeDetector;
import se.deversity.asynctest.diagnostics.LockOrderValidator;
import se.deversity.asynctest.diagnostics.NonAtomicConcurrentMapUpdateDetector;

/**
 * What {@link AgentCollectionHooks} tells the check-then-act detector about a map that one thread
 * walks and clears while others add to it (#2013), the blocking-compute detector about a function
 * a map runs with a bin locked (#2325), and the lock-order validator about the bin itself (#2344).
 */
final class MapWalkHooks {

    private MapWalkHooks() { }

    private static @Nullable NonAtomicConcurrentMapUpdateDetector detector() {
        return AsyncTestContext.currentNonAtomicConcurrentMapUpdateDetector();
    }

    /** Notes that the calling thread took {@code view} of the map, or walks it itself for {@code null}. */
    static void walked(Map<?, ?> receiver, @Nullable Object view) {
        NonAtomicConcurrentMapUpdateDetector detector = detector();
        if (detector != null) {
            detector.agentWalked(receiver, view);
        }
    }

    /** Notes that the calling thread iterates {@code view}, or asks it for one element; it may be one of a map. */
    static void used(Object view, boolean iterates) {
        NonAtomicConcurrentMapUpdateDetector detector = detector();
        if (detector != null) {
            detector.agentViewUsed(view, iterates);
        }
    }

    /** {@return the walks other threads have under way, read before a store calls the map; {@code null} for none} */
    static @Nullable Object underWay(Map<?, ?> receiver) {
        NonAtomicConcurrentMapUpdateDetector detector = detector();
        return detector != null ? detector.agentStoring(receiver) : null;
    }

    /** Tells the walks {@link #underWay} answered that the store, which has returned, added {@code key}. */
    static void added(@Nullable Object walks, Map<?, ?> receiver, @Nullable Object key) {
        NonAtomicConcurrentMapUpdateDetector detector = walks == null ? null : detector();
        if (walks != null && detector != null) {
            detector.agentLate(walks, receiver, key);
        }
    }

    /** {@return {@code mapping}, setting {@code computed} when it gives the map a value to add} */
    static Function<Object, Object> noting(Function<Object, Object> mapping, AtomicBoolean computed) {
        return absent -> {
            Object value = mapping.apply(absent);
            computed.set(value != null);
            return value;
        };
    }

    /**
     * {@return {@code remapping}, setting {@code added} when it gives a key the map lacks a value, and
     * {@code removed} when it takes the value of one the map holds; {@code remapping} itself when nobody
     * asks} An update that finds nothing to remove must not pass for a removal: another thread may have
     * added the key since. Not only while the map is walked: a walk may begin while the update waits.
     */
    static @Nullable BiFunction<Object, Object, Object> noting(
            @Nullable BiFunction<Object, Object, Object> remapping, AtomicBoolean added, AtomicBoolean removed) {
        if (remapping == null || detector() == null) {
            return remapping;
        }
        return (key, held) -> {
            Object value = remapping.apply(key, held);
            added.set(held == null && value != null);
            removed.set(held != null && value == null);
            return value;
        };
    }

    /**
     * {@return {@code remapping} of a {@code merge}, clearing {@code computed} when it is called: the map
     * calls it for a key it holds, and stores the value itself for one it lacks} A map that retries after
     * the key was removed under it adds an entry although the function was called; that one is missed.
     */
    static BiFunction<Object, Object, Object> notingMerge(BiFunction<Object, Object, Object> remapping,
                                                          AtomicBoolean computed) {
        return (held, more) -> {
            computed.set(false);
            return remapping.apply(held, more);
        };
    }

    /**
     * {@return what {@code call} answers}, with what blocks inside it told to
     * {@link ConcurrentMapBlockingComputeDetector} when {@code receiver} keeps a bin locked for it (#2325).
     */
    private static @Nullable Object inFunctionOf(Map<?, ?> receiver, Supplier<@Nullable Object> call) {
        ConcurrentMapBlockingComputeDetector detector = receiver instanceof ConcurrentHashMap
                ? AsyncTestContext.currentConcurrentMapBlockingComputeDetector() : null;
        if (detector == null) {
            return call.get();
        }
        ConcurrentMapBlockingComputeDetector.Computation function = detector.computing(receiver);
        try {
            return call.get();
        } finally {
            function.end();
        }
    }

    /**
     * Tells {@link LockOrderValidator} that the calling thread has the lock of one key, which {@code key} stands for: the map
     * holds it while its function runs, so a lock taken there comes after it (#2344).
     */
    static void keyTaken(@Nullable Object key) {
        if (key != null) {
            LockOrderValidator order = AsyncTestContext.currentLockOrderValidator();
            if (order != null) {
                order.recordLockAcquisition(key);
            }
        }
    }

    /** Ends what {@link #keyTaken} began. */
    static void keyGivenBack(@Nullable Object key) {
        if (key != null) {
            LockOrderValidator order = AsyncTestContext.currentLockOrderValidator();
            if (order != null) {
                order.recordLockRelease(key);
            }
        }
    }

    /**
     * An update of {@code key} that runs no function takes the key's lock too, and waits for a function that has it. It nests
     * nothing, so it counts only for a thread that holds a lock already (#2344).
     */
    static void keyPassed(Map<?, ?> receiver, @Nullable Object key) {
        LockOrderValidator order = AsyncTestContext.currentLockOrderValidator();
        Object token = order != null && order.holdsAny() ? AtomicMapUpdateTokens.tokenFor(receiver, key) : null;
        if (order != null && token != null) {
            order.recordLockAcquisition(token);
            order.recordLockRelease(token);
        }
    }

    /**
     * {@return {@code mapping}, holding the lock of {@code key} while it runs} A {@code computeIfAbsent} that finds the key
     * takes no lock and calls no function, so it is the function and not the call that says the lock was taken.
     */
    static @Nullable Function<Object, Object> holdingKey(@Nullable Object key, @Nullable Function<Object, Object> mapping) {
        if (key == null || mapping == null || AsyncTestContext.currentLockOrderValidator() == null) {
            return mapping;
        }
        return absent -> {
            keyTaken(key);
            try {
                return mapping.apply(absent);
            } finally {
                keyGivenBack(key);
            }
        };
    }

    /** {@return what {@code receiver.computeIfAbsent} answers} */
    static @Nullable Object computeIfAbsent(Map<Object, Object> receiver, Object key,
                                            @Nullable Function<Object, Object> mapping) {
        return inFunctionOf(receiver, () -> receiver.computeIfAbsent(key, mapping));
    }

    /** {@return what {@code receiver.compute} answers}, noting an entry it added or took out. */
    static @Nullable Object compute(Map<Object, Object> receiver, Object key,
                                    @Nullable BiFunction<Object, Object, Object> remapping) {
        Object walks = underWay(receiver);
        AtomicBoolean added = new AtomicBoolean();
        AtomicBoolean removed = new AtomicBoolean();
        Object current = inFunctionOf(receiver, () -> receiver.compute(key, noting(remapping, added, removed)));
        if (added.get()) {
            added(walks, receiver, key);
        } else if (removed.get()) {
            taken(receiver, key);
        }
        return current;
    }

    /** {@return what {@code receiver.computeIfPresent} answers}, noting an entry it took out. */
    static @Nullable Object computeIfPresent(Map<Object, Object> receiver, Object key,
                                             @Nullable BiFunction<Object, Object, Object> remapping) {
        AtomicBoolean removed = new AtomicBoolean();
        Object current = inFunctionOf(receiver,
                () -> receiver.computeIfPresent(key, noting(remapping, new AtomicBoolean(), removed)));
        if (removed.get()) {
            taken(receiver, key);
        }
        return current;
    }

    /** {@return what {@code receiver.merge} answers}, noting an entry it added or took out. */
    static @Nullable Object merge(Map<Object, Object> receiver, Object key, Object value,
                                  @Nullable BiFunction<Object, Object, Object> remapping) {
        Object walks = underWay(receiver);
        AtomicBoolean absent = new AtomicBoolean(true);
        Object merged = inFunctionOf(receiver, () -> receiver.merge(key, value,
                walks == null || remapping == null ? remapping : notingMerge(remapping, absent)));
        if (merged == null) {
            taken(receiver, key);
        } else if (absent.get()) {
            added(walks, receiver, key);
        }
        return merged;
    }

    /**
     * {@return those of {@code keys} that {@code receiver} lacks, for {@link #added} once a
     * {@code putAll} returned} Empty when nobody walks the map, and for one that is not the JDK's own,
     * which may do anything when it is asked. A few keys at most are looked up, each once.
     */
    static List<Object> lacking(@Nullable Object walks, Map<?, ?> receiver, List<Object> keys) {
        NonAtomicConcurrentMapUpdateDetector detector = walks == null ? null : detector();
        return detector == null ? List.of() : detector.agentLacks(receiver, keys);
    }

    /** Notes that a conditional removal, or a function that answered {@code null}, took {@code key} out. */
    static void taken(Map<?, ?> receiver, @Nullable Object key) {
        NonAtomicConcurrentMapUpdateDetector detector = detector();
        if (detector != null) {
            detector.agentTaken(receiver, key);
        }
    }
}
