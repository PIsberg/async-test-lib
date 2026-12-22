package se.deversity.asynctest;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.diagnostics.NonAtomicConcurrentMapUpdateDetector;

/**
 * What {@link AgentCollectionHooks} tells the check-then-act detector about a map that one thread
 * walks and clears while others add to it (#2013).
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

    /** Notes that a conditional removal took {@code key} out. */
    static void taken(Map<?, ?> receiver, @Nullable Object key) {
        NonAtomicConcurrentMapUpdateDetector detector = detector();
        if (detector != null) {
            detector.agentTaken(receiver, key);
        }
    }
}
