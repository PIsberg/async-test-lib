package se.deversity.asynctest.telemetry;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.atomic.AtomicMarkableReference;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;
import java.util.concurrent.atomic.AtomicStampedReference;
import java.util.function.BinaryOperator;
import java.util.function.IntBinaryOperator;
import java.util.function.IntUnaryOperator;
import java.util.function.LongBinaryOperator;
import java.util.function.LongUnaryOperator;
import java.util.function.UnaryOperator;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.diagnostics.HeldLocks;

/**
 * Every {@link TelemetryRegistry} hook does what the JDK call it replaces does when that call is given something odd.
 *
 * <p>{@link TelemetryRegistryHooksMatchTheJdkTest} compares the calls that work. This one finds the hooks by
 * reflection and gives each a {@code null}, an index past the end, a handle on a {@code final} field, an adapted
 * handle whose field the library cannot name, and a function that changes the slot it is updating. A woven program
 * has to see the same result, or the same exception, as an unwoven one. Pinned before the class is split (#2333).
 */
class HooksOnOddArgumentsMatchTheJdkTest {

    /** The fields the handles and updaters name. */
    static final class Bean {
        volatile int count = 5;
        volatile long tally = 5L;
        volatile Object ref = "a";
        final int fixedCount;
        final long fixedTally;
        final Object fixedRef;

        Bean() {
            fixedCount = 5;
            fixedTally = 5L;
            fixedRef = "a";
        }

        @Override
        public String toString() {
            return count + "/" + tally + "/" + ref + "/" + fixedCount + "/" + fixedTally + "/" + fixedRef;
        }
    }

    static volatile Object staticRef = "a";
    static final Object FIXED_STATIC_REF = new StringBuilder("a").toString();

    /** What one call is made with. The state is read afterwards; {@code interfere} changes the slot under a function. */
    private record Subject(String name, Object target, List<Object> leading, Object state, Runnable interfere) {
    }

    /** How a call ended: a value or an exception, how often it ran its function, and what it left behind. */
    private record Outcome(String result, int functionCalls, String state) {
    }

    private int functionCalls;

    @BeforeEach
    void drainWhatTheHooksPublish() {
        TelemetryRegistry.start();
    }

    @AfterEach
    void stopDraining() {
        TelemetryRegistry.stop();
        reset();
    }

    private static void reset() {
        SpinLocks.resetForTesting();
        HeldLocks.clear();
        staticRef = "a";
    }

    @Test
    @DisplayName("every hook ends as the JDK call does, whatever it is given, with no test installed")
    void withNoTestInstalled() throws Exception {
        assertEveryHookMatches();
    }

    @Test
    @DisplayName("every hook ends as the JDK call does, whatever it is given, with an ABAProblemDetector installed")
    void withTheAbaDetectorInstalled() throws Exception {
        AsyncTestContext context =
                new AsyncTestContext(AsyncTestConfig.builder().detectABAProblem(true).build());
        context.markInvocationStart();
        AsyncTestContext.install(context);
        try {
            assertEveryHookMatches();
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    private void assertEveryHookMatches() throws Exception {
        TreeSet<String> hooks = new TreeSet<>();
        List<String> differ = new ArrayList<>();
        int calls = 0;
        for (Method hook : TelemetryRegistry.class.getDeclaredMethods()) {
            String jdkName = jdkNameOf(hook);
            if (jdkName == null) {
                continue;
            }
            hooks.add(hook.getName());
            int subjects = subjectsOf(hook).size();
            for (int s = 0; s < subjects; s++) {
                for (int values = 0; values < VALUES; values++) {
                    Outcome woven = call(hook, jdkName, subjectsOf(hook).get(s), values, true);
                    reset();
                    Subject twin = subjectsOf(hook).get(s);
                    Outcome plain = call(hook, jdkName, twin, values, false);
                    reset();
                    calls++;
                    if (!woven.equals(plain)) {
                        differ.add(hook.getName() + Arrays.toString(hook.getParameterTypes()) + " on " + twin.name() + ", values "
                                + values + ": the hook gave " + woven + ", the JDK " + plain);
                    }
                }
            }
        }
        assertTrue(hooks.size() > 330, "found only " + hooks.size() + " hooks: " + hooks);
        assertTrue(differ.isEmpty(), differ.size() + " of " + calls + " calls differ:\n" + String.join("\n", differ));
    }

    /** {@return the name of the JDK method the hook stands for} {@code null} for a method that is no such hook. */
    private static String jdkNameOf(Method hook) {
        if (!Modifier.isPublic(hook.getModifiers()) || hook.isSynthetic() || hook.getParameterCount() == 0) {
            return null;
        }
        String name = hook.getName().replaceFirst("(Ignored|Unrelated)$", "");
        Class<?> on = hook.getParameterTypes()[0];
        if (on == VarHandle.class) {
            return name.replaceFirst("((Array|Static)?ReferenceHandle|Int|Long)$", "");
        }
        if (on == AtomicIntegerFieldUpdater.class || on == AtomicLongFieldUpdater.class
                || on == AtomicReferenceFieldUpdater.class) {
            return name.replaceFirst("(Int|Long|Reference)Updater$", "");
        }
        if (on == AtomicReferenceArray.class || on == AtomicStampedReference.class || on == AtomicMarkableReference.class) {
            return name.replaceFirst("(ReferenceArray|StampedReference|MarkableReference)$", "");
        }
        return on.getPackage() == AtomicInteger.class.getPackage()
                ? name.replaceFirst(on.getSimpleName() + "$", "") : null;
    }

    // ---- what a call is made on ----------------------------------------------------------------

    private static List<Subject> subjectsOf(Method hook) throws ReflectiveOperationException {
        Class<?> on = hook.getParameterTypes()[0];
        List<Subject> subjects = new ArrayList<>();
        if (on == VarHandle.class) {
            handleSubjects(hook.getName(), subjects);
        } else if (on == AtomicIntegerFieldUpdater.class) {
            updaterSubjects(subjects, AtomicIntegerFieldUpdater.newUpdater(Bean.class, "count"));
        } else if (on == AtomicLongFieldUpdater.class) {
            updaterSubjects(subjects, AtomicLongFieldUpdater.newUpdater(Bean.class, "tally"));
        } else if (on == AtomicReferenceFieldUpdater.class) {
            updaterSubjects(subjects, AtomicReferenceFieldUpdater.newUpdater(Bean.class, Object.class, "ref"));
        } else {
            atomicSubjects(on, subjects);
        }
        return subjects;
    }

    private static void handleSubjects(String hook, List<Subject> subjects) throws ReflectiveOperationException {
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        if (hook.contains("StaticReferenceHandle")) {
            VarHandle field = lookup.findStaticVarHandle(HooksOnOddArgumentsMatchTheJdkTest.class, "staticRef", Object.class);
            VarHandle fixed = lookup.findStaticVarHandle(HooksOnOddArgumentsMatchTheJdkTest.class, "FIXED_STATIC_REF",
                    Object.class);
            Object state = new Object() {
                @Override
                public String toString() {
                    return staticRef + "/" + FIXED_STATIC_REF;
                }
            };
            subjects.add(new Subject("a static field", field, List.of(), state, null));
            subjects.add(new Subject("a static final field", fixed, List.of(), state, null));
            subjects.add(new Subject("an adapted static handle", adapted(field), List.of(), state, null));
            return;
        }
        if (hook.contains("ArrayReferenceHandle")) {
            VarHandle elements = MethodHandles.arrayElementVarHandle(Object[].class);
            for (VarHandle handle : List.of(elements, adapted(elements))) {
                String kind = handle == elements ? "" : " through an adapted handle";
                for (int index : new int[] {1, 2, -1}) {
                    Object[] array = {"z", "a"};
                    subjects.add(new Subject("element " + index + kind, handle, List.of(array, index), array, null));
                }
                subjects.add(new Subject("a null array" + kind, handle, Arrays.asList(null, 0), "", null));
            }
            return;
        }
        List<VarHandle> handles = new ArrayList<>();
        boolean any = hook.contains("ReferenceHandle"); // the weaver's choice where it cannot see the field's type
        if (any) {
            handles.add(lookup.findVarHandle(Bean.class, "ref", Object.class));
            handles.add(lookup.findVarHandle(Bean.class, "fixedRef", Object.class));
        }
        if (any && hook.startsWith("get") && !hook.startsWith("getAnd") || hook.matches(".*Int(Unrelated)?")) {
            handles.add(lookup.findVarHandle(Bean.class, "count", int.class));
            handles.add(lookup.findVarHandle(Bean.class, "fixedCount", int.class));
        }
        if (any && hook.startsWith("get") && !hook.startsWith("getAnd") || hook.matches(".*Long(Unrelated)?")) {
            handles.add(lookup.findVarHandle(Bean.class, "tally", long.class));
            handles.add(lookup.findVarHandle(Bean.class, "fixedTally", long.class));
        }
        for (VarHandle direct : List.copyOf(handles)) {
            handles.add(adapted(direct));
        }
        for (VarHandle handle : handles) {
            Bean bean = new Bean();
            subjects.add(new Subject(handle.toString(), handle, List.of(bean), bean, null));
            subjects.add(new Subject(handle + " of null", handle, Arrays.asList((Object) null), "", null));
        }
    }

    /**
     * {@return the same field or element, behind an identity function} Called by reflection: the method is a preview API
     * in JDK 21, which only the compiler minds.
     */
    private static VarHandle adapted(VarHandle handle) throws ReflectiveOperationException {
        MethodHandle identity = MethodHandles.identity(handle.varType());
        return (VarHandle) MethodHandles.class
                .getMethod("filterValue", VarHandle.class, MethodHandle.class, MethodHandle.class)
                .invoke(null, handle, identity, identity);
    }

    private static void updaterSubjects(List<Subject> subjects, Object updater) {
        Bean bean = new Bean();
        subjects.add(new Subject("a field", updater, List.of(bean), bean, () -> {
            bean.count = 9;
            bean.tally = 9L;
            bean.ref = "between";
        }));
        subjects.add(new Subject("a field of null", updater, Arrays.asList((Object) null), "", null));
        subjects.add(new Subject("a field of something else", updater, List.of("no bean"), "", null));
    }

    private static void atomicSubjects(Class<?> on, List<Subject> subjects) {
        if (on == AtomicInteger.class) {
            AtomicInteger one = new AtomicInteger(5);
            subjects.add(new Subject("5", one, List.of(), one, () -> one.set(9)));
        } else if (on == AtomicLong.class) {
            AtomicLong one = new AtomicLong(5L);
            subjects.add(new Subject("5L", one, List.of(), one, () -> one.set(9L)));
        } else if (on == AtomicBoolean.class) {
            for (boolean held : new boolean[] {false, true}) {
                AtomicBoolean one = new AtomicBoolean(held);
                subjects.add(new Subject("" + held, one, List.of(), one, null));
            }
        } else if (on == AtomicReference.class) {
            AtomicReference<Object> one = new AtomicReference<>("a");
            subjects.add(new Subject("a", one, List.of(), one, () -> one.set("between")));
        } else if (on == AtomicStampedReference.class) {
            AtomicStampedReference<Object> one = new AtomicStampedReference<>("a", 5);
            subjects.add(new Subject("a, 5", one, List.of(), new Object() {
                @Override
                public String toString() {
                    return one.getReference() + "/" + one.getStamp();
                }
            }, null));
        } else if (on == AtomicMarkableReference.class) {
            AtomicMarkableReference<Object> one = new AtomicMarkableReference<>("a", true);
            subjects.add(new Subject("a, marked", one, List.of(), new Object() {
                @Override
                public String toString() {
                    return one.getReference() + "/" + one.isMarked();
                }
            }, null));
        } else {
            for (int index : new int[] {1, 2, -1}) {
                subjects.add(element(on, index));
            }
            subjects.add(new Subject("null", null, List.of(0), "", null));
            return;
        }
        subjects.add(new Subject("null", null, List.of(), "", null));
    }

    private static Subject element(Class<?> on, int index) {
        String name = "element " + index;
        if (on == AtomicIntegerArray.class) {
            AtomicIntegerArray array = new AtomicIntegerArray(new int[] {3, 5});
            return new Subject(name, array, List.of(index), array, () -> array.set(1, 9));
        }
        if (on == AtomicLongArray.class) {
            AtomicLongArray array = new AtomicLongArray(new long[] {3L, 5L});
            return new Subject(name, array, List.of(index), array, () -> array.set(1, 9L));
        }
        AtomicReferenceArray<Object> array = new AtomicReferenceArray<>(new Object[] {"z", "a"});
        return new Subject(name, array, List.of(index), array, () -> array.set(1, "between"));
    }

    // ---- the call ------------------------------------------------------------------------------

    /** How many ways the remaining arguments are filled in. */
    private static final int VALUES = 5;

    /** By way: the first number after the leading arguments, then the next. The slots hold 5. */
    private static final int[][] NUMBERS = {{5, 7}, {4, 7}, {5, 0}, {0, 1}, {1, 5}};
    private static final Object[][] REFERENCES = {{"a", "b"}, {"other", "b"}, {"a", null}, {null, "b"}, {"b", "a"}};

    private Outcome call(Method hook, String jdkName, Subject subject, int values, boolean woven) throws Exception {
        functionCalls = 0;
        List<Object> arguments = new ArrayList<>(subject.leading());
        Class<?>[] types = hook.getParameterTypes();
        List<Object> out = new ArrayList<>();
        int number = 0;
        int reference = 0;
        int flag = 0;
        for (int i = 1 + subject.leading().size(); i < types.length; i++) {
            Class<?> type = types[i];
            if (type == int.class) {
                arguments.add(NUMBERS[values][number++]);
            } else if (type == long.class) {
                arguments.add((long) NUMBERS[values][number++]);
            } else if (type == boolean.class) {
                arguments.add((values >> flag++ & 1) == 0);
            } else if (type == int[].class || type == boolean[].class) {
                Object holder = type == int[].class ? new int[values == 1 ? 0 : 1] : new boolean[values == 1 ? 0 : 1];
                out.add(holder);
                arguments.add(holder);
            } else if (type == Object.class) {
                arguments.add(REFERENCES[values][reference++]);
            } else {
                arguments.add(values == 3 ? null : function(type, values == 1 ? subject.interfere() : null));
            }
        }
        Object result = woven ? viaHook(hook, subject, arguments) : viaJdk(hook, jdkName, subject, arguments);
        // A weak swap may fail for nothing on some processors, so one that could win gets the time to.
        boolean weak = jdkName.startsWith("weak");
        for (int attempt = 0; weak && attempt < 20 && Boolean.FALSE.equals(result); attempt++) {
            result = woven ? viaHook(hook, subject, arguments) : viaJdk(hook, jdkName, subject, arguments);
        }
        StringBuilder state = new StringBuilder(describe(subject.state()));
        out.forEach(holder -> state.append(describe(holder)));
        return new Outcome(describe(result), functionCalls, state.toString());
    }

    private static Object viaHook(Method hook, Subject subject, List<Object> arguments) throws Exception {
        List<Object> all = new ArrayList<>();
        all.add(subject.target());
        all.addAll(arguments);
        try {
            return hook.invoke(null, all.toArray());
        } catch (InvocationTargetException e) {
            return e.getCause().getClass();
        }
    }

    private static Object viaJdk(Method hook, String jdkName, Subject subject, List<Object> arguments) throws Exception {
        Object result;
        if (subject.target() instanceof VarHandle handle) {
            try {
                result = handle.toMethodHandle(VarHandle.AccessMode.valueFromMethodName(jdkName))
                        .invokeWithArguments(arguments);
            } catch (Throwable e) { // NOPMD AvoidCatchingThrowable - the exception is the outcome
                return e.getClass();
            }
        } else {
            Class<?>[] types = hook.getParameterTypes();
            Method method = types[0].getMethod(jdkName, Arrays.copyOfRange(types, 1, types.length));
            if (subject.target() == null) {
                return NullPointerException.class;
            }
            try {
                result = method.invoke(subject.target(), arguments.toArray());
            } catch (InvocationTargetException e) {
                return e.getCause().getClass();
            }
        }
        return hook.getReturnType() == void.class ? null : result;
    }

    /** {@return a function of {@code type}} On its first call it runs {@code interfere}, so what it returns then is lost. */
    private Object function(Class<?> type, Runnable interfere) {
        Runnable called = () -> {
            if (functionCalls++ == 0 && interfere != null) {
                interfere.run();
            }
        };
        if (type == IntUnaryOperator.class) {
            return (IntUnaryOperator) held -> {
                called.run();
                return held + 2;
            };
        }
        if (type == IntBinaryOperator.class) {
            return (IntBinaryOperator) (held, given) -> {
                called.run();
                return held * 10 + given;
            };
        }
        if (type == LongUnaryOperator.class) {
            return (LongUnaryOperator) held -> {
                called.run();
                return held + 2;
            };
        }
        if (type == LongBinaryOperator.class) {
            return (LongBinaryOperator) (held, given) -> {
                called.run();
                return held * 10 + given;
            };
        }
        if (type == UnaryOperator.class) {
            return (UnaryOperator<Object>) held -> {
                called.run();
                return held + "+";
            };
        }
        if (type == BinaryOperator.class) {
            return (BinaryOperator<Object>) (held, given) -> {
                called.run();
                return held + "+" + given;
            };
        }
        throw new AssertionError("no function for " + type);
    }

    private static String describe(Object value) {
        if (value instanceof Object[] array) {
            return Arrays.toString(array);
        }
        if (value instanceof int[] array) {
            return Arrays.toString(array);
        }
        return value instanceof boolean[] array ? Arrays.toString(array) : String.valueOf(value);
    }
}
