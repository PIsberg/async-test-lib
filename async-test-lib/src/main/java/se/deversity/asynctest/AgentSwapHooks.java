package se.deversity.asynctest;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.AtomicReferenceValueIdentityCasDetector;

import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Tells {@code ATOMIC_REFERENCE_VALUE_IDENTITY_CAS} (#2332) what the woven atomics hold and which swaps they refuse.
 *
 * <p>Whoever is about to store says so first, with what is there. Every object that is ever in a reference is then known
 * before it leaves: a store put it there, or it is the first one and the first store finds it.
 *
 * @since 1.18.0
 */
@API(status = Status.INTERNAL)
public final class AgentSwapHooks {

    private AgentSwapHooks() {
    }

    /**
     * {@code next} is about to replace what {@code slot} holds, or to be offered in its place.
     *
     * @param slot the atomic the call site invoked
     * @param next the reference to store
     */
    public static void storing(@Nullable AtomicReference<Object> slot, @Nullable Object next) {
        AtomicReferenceValueIdentityCasDetector detector = AsyncTestContext.currentAtomicReferenceValueIdentityCasDetector();
        if (detector != null && slot != null) {
            detector.recordInReference(slot.getPlain());
            detector.recordInReference(next);
        }
    }

    /**
     * {@link #storing(AtomicReference, Object)} for an element.
     *
     * @param slots the array the call site invoked
     * @param index the element's index; one out of range is left to the program's own call to refuse
     * @param next  the reference to store
     */
    public static void storing(@Nullable AtomicReferenceArray<Object> slots, int index, @Nullable Object next) {
        AtomicReferenceValueIdentityCasDetector detector = AsyncTestContext.currentAtomicReferenceValueIdentityCasDetector();
        if (detector != null && slots != null && index >= 0 && index < slots.length()) {
            detector.recordInReference(slots.getPlain(index));
            detector.recordInReference(next);
        }
    }

    /**
     * {@link #storing(AtomicReference, Object)} for a caller that has read the slot.
     *
     * @param there what the slot holds
     * @param next  the reference to store
     */
    public static void replacing(@Nullable Object there, @Nullable Object next) {
        AtomicReferenceValueIdentityCasDetector detector = AsyncTestContext.currentAtomicReferenceValueIdentityCasDetector();
        if (detector != null) {
            detector.recordInReference(there);
            detector.recordInReference(next);
        }
    }

    /**
     * A swap was refused because {@code found} is not the object {@code expected}.
     *
     * @param reference the simple name of the class that refused it
     * @param expected  the reference the slot had to hold
     * @param found     the one it held
     */
    public static void refused(String reference, @Nullable Object expected, @Nullable Object found) {
        AtomicReferenceValueIdentityCasDetector detector = AsyncTestContext.currentAtomicReferenceValueIdentityCasDetector();
        if (detector != null) {
            detector.recordRefused(reference, expected, found);
        }
    }
}
