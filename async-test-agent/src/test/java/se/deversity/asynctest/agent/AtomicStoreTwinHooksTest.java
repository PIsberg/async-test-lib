package se.deversity.asynctest.agent;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.objectweb.asm.Type;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The weaver substitutes a store whose value was not built from a read with the hook it would
 * otherwise have used, plus {@code Unrelated} (#1187). Each such twin must exist with the same
 * parameters and a {@code void} result, or the woven call site fails to link at run time.
 *
 * <p>The store forms listed here are exactly the ones the weaver's atomic tables substitute. The
 * arithmetic updates get the same twin when no read decides whether they run (#1611).
 */
class AtomicStoreTwinHooksTest {

    @Test
    void everyIntegerStoreFormTheWeaverSubstitutesHasAnUnrelatedTwin() throws NoSuchMethodException {
        for (String form : new String[] {"set", "lazySet", "setPlain", "setOpaque", "setRelease"}) {
            Method twin = TelemetryRegistry.class.getMethod(
                    form + "AtomicIntegerUnrelated", AtomicInteger.class, int.class);
            assertEquals(void.class, twin.getReturnType(), form + "AtomicIntegerUnrelated must be void");
        }
    }

    @Test
    void everyIntegerUpdateFormTheWeaverSubstitutesHasAnUnrelatedTwin() throws NoSuchMethodException {
        for (String form : new String[] {"incrementAndGet", "getAndIncrement", "decrementAndGet",
                "getAndDecrement"}) {
            Method twin = TelemetryRegistry.class.getMethod(form + "AtomicIntegerUnrelated", AtomicInteger.class);
            assertEquals(int.class, twin.getReturnType(), form + "AtomicIntegerUnrelated must return int");
        }
        for (String form : new String[] {"addAndGet", "getAndAdd"}) {
            Method twin = TelemetryRegistry.class.getMethod(
                    form + "AtomicIntegerUnrelated", AtomicInteger.class, int.class);
            assertEquals(int.class, twin.getReturnType(), form + "AtomicIntegerUnrelated must return int");
        }
    }

    @Test
    void everyLongUpdateFormTheWeaverSubstitutesHasAnUnrelatedTwin() throws NoSuchMethodException {
        for (String form : new String[] {"incrementAndGet", "getAndIncrement", "decrementAndGet",
                "getAndDecrement"}) {
            Method twin = TelemetryRegistry.class.getMethod(form + "AtomicLongUnrelated", AtomicLong.class);
            assertEquals(long.class, twin.getReturnType(), form + "AtomicLongUnrelated must return long");
        }
        for (String form : new String[] {"addAndGet", "getAndAdd"}) {
            Method twin = TelemetryRegistry.class.getMethod(
                    form + "AtomicLongUnrelated", AtomicLong.class, long.class);
            assertEquals(long.class, twin.getReturnType(), form + "AtomicLongUnrelated must return long");
        }
    }

    @Test
    void everyUpdaterAndHandleUpdateFormHasAnUnrelatedTwinWithTheSameSignature() throws NoSuchMethodException {
        for (String hook : new String[] {"incrementAndGetIntUpdater", "getAndIncrementIntUpdater",
                "decrementAndGetIntUpdater", "getAndDecrementIntUpdater", "addAndGetIntUpdater",
                "getAndAddIntUpdater", "incrementAndGetLongUpdater", "getAndIncrementLongUpdater",
                "decrementAndGetLongUpdater", "getAndDecrementLongUpdater", "addAndGetLongUpdater",
                "getAndAddLongUpdater", "getAndAddInt", "getAndAddAcquireInt", "getAndAddReleaseInt",
                "getAndAddLong", "getAndAddAcquireLong", "getAndAddReleaseLong"}) {
            Method plain = java.util.Arrays.stream(TelemetryRegistry.class.getMethods())
                    .filter(m -> m.getName().equals(hook)).findFirst().orElseThrow();
            Method twin = TelemetryRegistry.class.getMethod(hook + "Unrelated", plain.getParameterTypes());
            assertEquals(plain.getReturnType(), twin.getReturnType(), hook + "Unrelated must return what " + hook + " does");
        }
    }

    /**
     * A call through a subclass of {@code AtomicInteger} or {@code AtomicLong} that the taint
     * analysis judges always takes the twin (#2105), so every judged form the subclass path
     * substitutes needs one. Derived from the weaver's own tables, so a form added to a table without
     * its twin goes red here rather than at run time.
     */
    @Test
    void everyJudgedFormSubstitutedThroughASubclassHasAnUnrelatedTwin() {
        List<String> missing = new ArrayList<>();
        int judged = 0;
        for (Class<?> owner : List.of(AtomicInteger.class, AtomicLong.class)) {
            String internal = Type.getInternalName(owner);
            for (Method method : owner.getMethods()) {
                String descriptor = Type.getMethodDescriptor(method);
                boolean throughSubclass = owner == AtomicInteger.class
                        ? FieldAccessWeaver.substitutedOnSubclasses(method.getName(), descriptor)
                        : FieldAccessWeaver.substitutedOnLongSubclasses(method.getName(), descriptor);
                if (Modifier.isStatic(method.getModifiers()) || !throughSubclass
                        || !AtomicStoreTaintAnalysis.isJudged(internal, method.getName(), descriptor)) {
                    continue;
                }
                judged++;
                FieldAccessWeaver.Substitution substitution =
                        FieldAccessWeaver.spinLockSubstitution(internal, method.getName(), descriptor);
                String twin = substitution.hook() + "Unrelated";
                boolean found = java.util.Arrays.stream(TelemetryRegistry.class.getMethods())
                        .anyMatch(m -> m.getName().equals(twin)
                                && Type.getMethodDescriptor(m).equals(substitution.descriptor()));
                if (!found) {
                    missing.add(twin + substitution.descriptor());
                }
            }
        }
        assertTrue(judged >= 18, "only " + judged + " judged forms are substituted through a subclass");
        assertEquals(List.of(), missing, "a judged form substituted through a subclass has no Unrelated twin");
    }

    @Test
    void everyLongStoreFormTheWeaverSubstitutesHasAnUnrelatedTwin() throws NoSuchMethodException {
        for (String form : new String[] {"set", "lazySet", "setRelease"}) {
            Method twin = TelemetryRegistry.class.getMethod(
                    form + "AtomicLongUnrelated", AtomicLong.class, long.class);
            assertEquals(void.class, twin.getReturnType(), form + "AtomicLongUnrelated must be void");
        }
    }
}
