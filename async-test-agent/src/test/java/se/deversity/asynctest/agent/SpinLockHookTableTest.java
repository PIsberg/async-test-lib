package se.deversity.asynctest.agent;

import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.lang.invoke.CallSite;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;
import java.util.concurrent.atomic.AtomicMarkableReference;
import java.util.concurrent.atomic.AtomicStampedReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins that every spinlock and reference-slot call the weaver substitutes names a hook the registry
 * really has, and that the release forms #667 and the offer and take forms #664 added are among
 * them.
 *
 * <p>The weaver emits each hook by name and descriptor. A table entry whose hook is missing, or
 * whose descriptor differs by one parameter, weaves without complaint and fails only when the
 * user's code runs the call, with a {@code NoSuchMethodError} inside it. Enumerating the real
 * overloads of each receiver type, rather than the table, is what makes a typo in either visible.
 */
class SpinLockHookTableTest {

    private static final String REGISTRY_TYPE = Type.getInternalName(TelemetryRegistry.class);

    @Test
    @DisplayName("every substituted atomic or updater call names a registry hook with its exact stack shape")
    void everyAtomicSubstitutionResolvesToARegistryHook() {
        Set<String> substituted = new TreeSet<>();
        for (Class<?> owner : List.of(AtomicInteger.class, java.util.concurrent.atomic.AtomicLong.class,
                AtomicBoolean.class, AtomicIntegerFieldUpdater.class, AtomicLongFieldUpdater.class,
                AtomicIntegerArray.class, AtomicLongArray.class)) {
            for (Method method : owner.getMethods()) {
                if (Modifier.isStatic(method.getModifiers())) {
                    continue;
                }
                String descriptor = Type.getMethodDescriptor(method);
                FieldAccessWeaver.Substitution substitution = FieldAccessWeaver
                        .spinLockSubstitution(Type.getInternalName(owner), method.getName(), descriptor);
                if (substitution == null) {
                    continue;
                }
                assertHookExists(substitution);
                assertEquals(Type.getReturnType(descriptor), Type.getReturnType(substitution.descriptor()),
                        owner.getSimpleName() + "." + method.getName() + " must return what the call returned");
                substituted.add(owner.getSimpleName() + "." + method.getName());
            }
        }
        for (String form : List.of("AtomicInteger.setPlain", "AtomicInteger.setOpaque",
                "AtomicInteger.setRelease", "AtomicInteger.getAndUpdate", "AtomicInteger.updateAndGet",
                "AtomicInteger.getAndAccumulate", "AtomicInteger.accumulateAndGet",
                "AtomicInteger.weakCompareAndSet", "AtomicInteger.weakCompareAndSetAcquire",
                "AtomicInteger.weakCompareAndSetRelease", "AtomicInteger.compareAndExchangeAcquire",
                "AtomicInteger.compareAndExchangeRelease", "AtomicBoolean.setPlain",
                "AtomicBoolean.setOpaque", "AtomicBoolean.setRelease", "AtomicBoolean.weakCompareAndSet",
                "AtomicBoolean.weakCompareAndSetAcquire", "AtomicBoolean.weakCompareAndSetRelease",
                "AtomicBoolean.compareAndExchangeAcquire", "AtomicBoolean.compareAndExchangeRelease",
                "AtomicIntegerFieldUpdater.getAndUpdate", "AtomicIntegerFieldUpdater.updateAndGet",
                "AtomicIntegerFieldUpdater.getAndAccumulate",
                "AtomicIntegerFieldUpdater.accumulateAndGet")) {
            assertTrue(substituted.contains(form), form + " is a release the weaver observes since #667; "
                    + "substituted: " + substituted);
        }
    }

    /**
     * A call made through a subclass of {@code AtomicInteger} is substituted too (#2105), which is
     * sound only for a form no subclass can override: the hook runs {@code AtomicInteger}'s own
     * method, and an override in a subclass of the call's owner cannot be seen at the call site.
     */
    @Test
    @DisplayName("every AtomicInteger form substituted through a subclass is final")
    void everyAtomicIntegerFormSubstitutedThroughASubclassIsFinal() {
        int onSubclasses = 0;
        for (Method method : AtomicInteger.class.getMethods()) {
            String descriptor = Type.getMethodDescriptor(method);
            if (Modifier.isStatic(method.getModifiers())
                    || !FieldAccessWeaver.substitutedOnSubclasses(method.getName(), descriptor)) {
                continue;
            }
            onSubclasses++;
            assertTrue(Modifier.isFinal(method.getModifiers()), "AtomicInteger." + method.getName()
                    + " is substituted through a subclass, so it must be final");
        }
        assertTrue(onSubclasses > 10, "only " + onSubclasses + " forms are substituted through a subclass");
        assertTrue(FieldAccessWeaver.spinLockSubstitution(Type.getInternalName(AtomicInteger.class),
                "intValue", "()I") != null, "intValue is substituted on an AtomicInteger");
        assertFalse(FieldAccessWeaver.substitutedOnSubclasses("intValue", "()I"),
                "but not through a subclass, which may override it");
    }

    /** {@link #everyAtomicIntegerFormSubstitutedThroughASubclassIsFinal} for {@code AtomicLong} (#2105). */
    @Test
    @DisplayName("every AtomicLong form substituted through a subclass is final")
    void everyAtomicLongFormSubstitutedThroughASubclassIsFinal() {
        int onSubclasses = 0;
        for (Method method : java.util.concurrent.atomic.AtomicLong.class.getMethods()) {
            String descriptor = Type.getMethodDescriptor(method);
            if (Modifier.isStatic(method.getModifiers())
                    || !FieldAccessWeaver.substitutedOnLongSubclasses(method.getName(), descriptor)) {
                continue;
            }
            onSubclasses++;
            assertTrue(Modifier.isFinal(method.getModifiers()), "AtomicLong." + method.getName()
                    + " is substituted through a subclass, so it must be final");
        }
        assertTrue(onSubclasses > 10, "only " + onSubclasses + " forms are substituted through a subclass");
        assertFalse(FieldAccessWeaver.substitutedOnLongSubclasses("longValue", "()J"),
                "longValue is not substituted through a subclass, which may override it");
    }

    /** What a handle reaches, for the types its calls are made with. */
    @SuppressWarnings("unused") // reached through handles alone
    private static final class Slots {
        volatile int number;
        volatile long total;
        volatile boolean ready;
        static volatile float shared;
        volatile String text;
    }

    @Test
    @DisplayName("every VarHandle call with a number or a flag is linked, and an int or a long field has a hook for it (#1317)")
    void everyVarHandleCallWithANumberIsLinked() throws ReflectiveOperationException {
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        VarHandle number = lookup.findVarHandle(Slots.class, "number", int.class);
        VarHandle total = lookup.findVarHandle(Slots.class, "total", long.class);
        VarHandle text = lookup.findVarHandle(Slots.class, "text", String.class);
        List<VarHandle> others = List.of(lookup.findVarHandle(Slots.class, "ready", boolean.class),
                lookup.findStaticVarHandle(Slots.class, "shared", float.class), MethodHandles.arrayElementVarHandle(byte[].class));
        int linked = 0;
        for (VarHandle.AccessMode mode : VarHandle.AccessMode.values()) {
            if (mode == VarHandle.AccessMode.GET || mode == VarHandle.AccessMode.GET_OPAQUE) { // which order nothing
                assertFalse(isLinked(mode, number.accessModeType(mode)), mode.methodName());
                continue;
            }
            for (VarHandle handle : List.of(number, total)) {
                MethodType type = handle.accessModeType(mode);
                assertTrue(isLinked(mode, type), mode.methodName() + type);
                assertTrue(isLinked(mode, type.wrap().changeParameterType(0, Slots.class)), mode.methodName() + type + ", boxed");
                MethodType erased = type.changeParameterType(0, Object.class).insertParameterTypes(0, VarHandle.class);
                String hook = mode.methodName() + (handle == number ? "Int" : "Long");
                assertHookExists(new FieldAccessWeaver.Substitution(hook, erased.toMethodDescriptorString()));
                if (AtomicStoreTaintAnalysis.isJudged(Type.getInternalName(VarHandle.class), mode.methodName(), type.toMethodDescriptorString())) {
                    assertHookExists(new FieldAccessWeaver.Substitution(hook + "Unrelated", erased.toMethodDescriptorString()));
                }
                linked++;
            }
            for (VarHandle handle : others) {
                assertTrue(isLinked(mode, handle.accessModeType(mode)), mode.methodName() + " on " + handle);
            }
            assertFalse(isLinked(mode, text.accessModeType(mode)), mode.methodName() + " of an object has a hook of its own");
        }
        assertTrue(linked > 50, "only " + linked + " calls");
        Method bootstrap = TelemetryRegistry.class.getMethod("handleCall", MethodHandles.Lookup.class, String.class, MethodType.class);
        assertEquals(CallSite.class, bootstrap.getReturnType());
    }

    private static boolean isLinked(VarHandle.AccessMode mode, MethodType type) {
        return HandleCalls.isLinked(Opcodes.INVOKEVIRTUAL, Type.getInternalName(VarHandle.class), mode.methodName(), type.toMethodDescriptorString());
    }

    @Test
    @DisplayName("every substituted reference-slot call names a registry hook with its exact stack shape (#664)")
    void everyReferenceSlotSubstitutionResolvesToARegistryHook() {
        Set<String> substituted = new TreeSet<>();
        for (Class<?> owner : List.of(AtomicReference.class, AtomicReferenceFieldUpdater.class,
                AtomicReferenceArray.class, AtomicStampedReference.class, AtomicMarkableReference.class)) {
            for (Method method : owner.getMethods()) {
                if (Modifier.isStatic(method.getModifiers())) {
                    continue;
                }
                String descriptor = Type.getMethodDescriptor(method);
                FieldAccessWeaver.Substitution substitution = FieldAccessWeaver
                        .referenceSlotSubstitution(Type.getInternalName(owner), method.getName(),
                                descriptor);
                if (substitution == null) {
                    continue;
                }
                assertHookExists(substitution);
                assertEquals(Type.getReturnType(descriptor), Type.getReturnType(substitution.descriptor()),
                        owner.getSimpleName() + "." + method.getName() + " must return what the call returned");
                substituted.add(owner.getSimpleName() + "." + method.getName());
            }
        }
        String handle = Type.getInternalName(VarHandle.class);
        String chunk = "Lcom/example/Chunk;";
        String receiver = "Lcom/example/Magazine;";
        for (String[] call : List.of(
                new String[] {"set", "(" + receiver + chunk + ")V"},
                new String[] {"setVolatile", "(" + receiver + chunk + ")V"},
                new String[] {"setRelease", "(" + receiver + chunk + ")V"},
                new String[] {"setOpaque", "(" + receiver + chunk + ")V"},
                new String[] {"compareAndSet", "(" + receiver + chunk + chunk + ")Z"},
                new String[] {"getAndSet", "(" + receiver + chunk + ")" + chunk},
                new String[] {"set", "(" + chunk + ")V"},
                new String[] {"setVolatile", "(" + chunk + ")V"},
                new String[] {"setRelease", "(" + chunk + ")V"},
                new String[] {"setOpaque", "(" + chunk + ")V"},
                new String[] {"compareAndSet", "(" + chunk + chunk + ")Z"},
                new String[] {"getAndSet", "(" + chunk + ")" + chunk},
                new String[] {"set", "([Ljava/lang/Object;I" + chunk + ")V"},
                new String[] {"setVolatile", "([Ljava/lang/Object;I" + chunk + ")V"},
                new String[] {"setRelease", "([Ljava/lang/Object;I" + chunk + ")V"},
                new String[] {"setOpaque", "([Ljava/lang/Object;I" + chunk + ")V"},
                new String[] {"compareAndSet", "([Ljava/lang/Object;I" + chunk + chunk + ")Z"},
                new String[] {"getAndSet", "([Ljava/lang/Object;I" + chunk + ")" + chunk},
                // The acquiring reads (#741): instance, static and array element.
                new String[] {"getVolatile", "(" + receiver + ")" + chunk},
                new String[] {"getAcquire", "(" + receiver + ")" + chunk},
                new String[] {"getVolatile", "()" + chunk},
                new String[] {"getAcquire", "()" + chunk},
                new String[] {"getVolatile", "([Ljava/lang/Object;I)" + chunk},
                new String[] {"getAcquire", "([Ljava/lang/Object;I)" + chunk},
                // The volatile exchange and weak swap (#1336): instance, static and array element.
                new String[] {"compareAndExchange", "(" + receiver + chunk + chunk + ")" + chunk},
                new String[] {"weakCompareAndSet", "(" + receiver + chunk + chunk + ")Z"},
                new String[] {"compareAndExchange", "(" + chunk + chunk + ")" + chunk},
                new String[] {"weakCompareAndSet", "(" + chunk + chunk + ")Z"},
                new String[] {"compareAndExchange", "([Ljava/lang/Object;I" + chunk + chunk + ")" + chunk},
                new String[] {"weakCompareAndSet", "([Ljava/lang/Object;I" + chunk + chunk + ")Z"},
                // A call whose answer is ignored declares no result, and stores all the same.
                new String[] {"getAndSet", "(" + receiver + chunk + ")V"},
                new String[] {"getAndSet", "(" + chunk + ")V"},
                new String[] {"getAndSet", "([Ljava/lang/Object;I" + chunk + ")V"},
                new String[] {"compareAndExchange", "(" + receiver + chunk + chunk + ")V"},
                new String[] {"compareAndExchange", "(" + chunk + chunk + ")V"},
                new String[] {"compareAndExchange", "([Ljava/lang/Object;I" + chunk + chunk + ")V"},
                new String[] {"compareAndExchangeAcquire", "(" + receiver + chunk + chunk + ")V"},
                new String[] {"compareAndExchangeRelease", "(" + receiver + chunk + chunk + ")V"},
                // And their acquire and release flavours (#1336).
                new String[] {"compareAndExchangeAcquire", "(" + receiver + chunk + chunk + ")" + chunk},
                new String[] {"weakCompareAndSetAcquire", "(" + receiver + chunk + chunk + ")Z"},
                new String[] {"compareAndExchangeRelease", "(" + receiver + chunk + chunk + ")" + chunk},
                new String[] {"weakCompareAndSetRelease", "(" + receiver + chunk + chunk + ")Z"},
                new String[] {"compareAndExchangeAcquire", "(" + chunk + chunk + ")" + chunk},
                new String[] {"weakCompareAndSetAcquire", "(" + chunk + chunk + ")Z"},
                new String[] {"compareAndExchangeRelease", "(" + chunk + chunk + ")" + chunk},
                new String[] {"weakCompareAndSetRelease", "(" + chunk + chunk + ")Z"},
                new String[] {"compareAndExchangeAcquire", "([Ljava/lang/Object;I" + chunk + chunk + ")" + chunk},
                new String[] {"weakCompareAndSetAcquire", "([Ljava/lang/Object;I" + chunk + chunk + ")Z"},
                new String[] {"compareAndExchangeRelease", "([Ljava/lang/Object;I" + chunk + chunk + ")" + chunk},
                new String[] {"weakCompareAndSetRelease", "([Ljava/lang/Object;I" + chunk + chunk + ")Z"})) {
            FieldAccessWeaver.Substitution substitution =
                    FieldAccessWeaver.referenceSlotSubstitution(handle, call[0], call[1]);
            assertTrue(substitution != null, "VarHandle." + call[0] + call[1] + " must be substituted");
            assertHookExists(substitution);
            if (call[0].startsWith("get") && !call[0].equals("getAndSet")) {
                assertEquals("Ljava/lang/Object;", Type.getReturnType(substitution.descriptor()).getDescriptor(),
                        "an acquiring read's hook returns Object, which the weaver narrows back");
            }
            substituted.add("VarHandle." + call[0]);
        }
        for (String[] untouched : List.<String[]>of(
                new String[] {"set", "(" + receiver + "I)V"},
                // A plain or opaque read orders nothing, so it is left alone.
                new String[] {"get", "(" + receiver + ")" + chunk},
                new String[] {"getOpaque", "(" + receiver + ")" + chunk},
                new String[] {"weakCompareAndSetPlain", "(" + receiver + chunk + chunk + ")Z"})) {
            assertTrue(FieldAccessWeaver.referenceSlotSubstitution(handle, untouched[0], untouched[1]) == null,
                    "not a reference slot the weaver observes: VarHandle." + untouched[0] + untouched[1]);
        }
        for (String form : List.of("AtomicReference.set", "AtomicReference.lazySet",
                "AtomicReference.setRelease", "AtomicReference.compareAndSet",
                "AtomicReference.getAndSet", "AtomicReference.get", "AtomicReference.getAcquire",
                "AtomicReferenceFieldUpdater.set", "AtomicReferenceFieldUpdater.get",
                "AtomicReferenceArray.get", "AtomicReferenceArray.getAcquire",
                "VarHandle.getVolatile", "VarHandle.getAcquire",
                "AtomicStampedReference.get", "AtomicStampedReference.getReference",
                "AtomicStampedReference.set", "AtomicStampedReference.compareAndSet",
                "AtomicStampedReference.weakCompareAndSet", "AtomicStampedReference.attemptStamp",
                "AtomicStampedReference.getStamp",
                "AtomicMarkableReference.get", "AtomicMarkableReference.getReference",
                "AtomicMarkableReference.isMarked", "AtomicMarkableReference.set",
                "AtomicMarkableReference.compareAndSet", "AtomicMarkableReference.weakCompareAndSet",
                "AtomicMarkableReference.attemptMark",
                "AtomicReferenceFieldUpdater.lazySet", "AtomicReferenceFieldUpdater.compareAndSet",
                "AtomicReferenceFieldUpdater.getAndSet", "AtomicReferenceArray.set",
                "AtomicReferenceArray.lazySet", "AtomicReferenceArray.setRelease",
                "AtomicReferenceArray.compareAndSet", "AtomicReferenceArray.getAndSet")) {
            assertTrue(substituted.contains(form), form + " is an offer, take or acquire the weaver observes "
                    + "since #664 (the gets since #741); substituted: " + substituted);
        }
        for (String form : List.of("AtomicReference.updateAndGet", "AtomicReference.getAndUpdate",
                "AtomicReference.accumulateAndGet", "AtomicReference.getAndAccumulate",
                "AtomicReference.compareAndExchange", "AtomicReference.weakCompareAndSetVolatile")) {
            assertTrue(substituted.contains(form), form + " stores with a volatile write, so the object "
                    + "it stores is published to the get that returns it (#1334); substituted: " + substituted);
        }
        for (String form : List.of("AtomicReferenceArray.updateAndGet", "AtomicReferenceArray.getAndUpdate",
                "AtomicReferenceArray.accumulateAndGet", "AtomicReferenceArray.getAndAccumulate",
                "AtomicReferenceArray.compareAndExchange", "AtomicReferenceArray.weakCompareAndSetVolatile",
                "AtomicReferenceFieldUpdater.updateAndGet", "AtomicReferenceFieldUpdater.getAndUpdate",
                "AtomicReferenceFieldUpdater.accumulateAndGet", "AtomicReferenceFieldUpdater.getAndAccumulate")) {
            assertTrue(substituted.contains(form), form + " stores with a volatile write, so the object "
                    + "it stores is published to the get that returns it (#1336); substituted: " + substituted);
        }
        for (String owner : List.of("AtomicReference", "AtomicReferenceArray", "VarHandle")) {
            for (String form : List.of("compareAndExchangeAcquire", "compareAndExchangeRelease",
                    "weakCompareAndSetAcquire", "weakCompareAndSetRelease")) {
                assertTrue(substituted.contains(owner + "." + form), owner + "." + form
                        + " orders the side it names (#1336); substituted: " + substituted);
            }
        }
        for (String form : List.of("AtomicReference.weakCompareAndSetPlain", "AtomicReference.weakCompareAndSet",
                "AtomicReference.setPlain", "AtomicReference.getPlain",
                "AtomicReferenceArray.weakCompareAndSetPlain", "AtomicReferenceArray.weakCompareAndSet",
                "AtomicReferenceArray.setPlain", "AtomicReferenceArray.getPlain")) {
            assertTrue(!substituted.contains(form), form + " has plain memory semantics and orders "
                    + "nothing: substituting it as a release would hide an unsafe publication");
        }
    }

    private static void assertHookExists(FieldAccessWeaver.Substitution substitution) {
        for (Method candidate : TelemetryRegistry.class.getMethods()) {
            if (candidate.getName().equals(substitution.hook())
                    && Modifier.isStatic(candidate.getModifiers())
                    && Type.getMethodDescriptor(candidate).equals(substitution.descriptor())) {
                return;
            }
        }
        throw new AssertionError("the weaver would emit " + REGISTRY_TYPE + "." + substitution.hook()
                + substitution.descriptor() + ", which the registry does not declare");
    }
}
