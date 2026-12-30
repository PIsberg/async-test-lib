package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.lang.invoke.VarHandle;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A parameter marked {@code @Nullable} takes {@code null}. Woven code hands over whatever the program had, so an entry point that
 * throws for a {@code null} it says it takes breaks the program under test. Pins the classes #2333 is to split, whose guards are
 * easily lost when the code moves, and finds a method added later by itself.
 */
class NullArgumentsAreAcceptedTest {

    /** {@return something to pass for {@code type}, which is no {@code null}} */
    private static Object any(Class<?> type) {
        if (type == boolean.class) {
            return true;
        } else if (type == int.class) {
            return 1;
        } else if (type == long.class) {
            return 1L;
        } else if (type == float.class) {
            return 1f;
        } else if (type == double.class) {
            return 1d;
        } else if (type == String.class) {
            return "com.example.NullArgumentsAreAccepted.value"; // a field no other test names, as some calls remember it
        } else if (type == Thread.class) {
            return new Thread(() -> { });
        } else if (type == HappensBefore.Stamp.class) {
            return HappensBefore.current();
        } else if (type == Map.class || type == ConcurrentMap.class) {
            return new ConcurrentHashMap<>();
        } else if (type == Collection.class) {
            return new ArrayList<>(List.of("a"));
        } else if (type == HappensBefore.Withdrawable.class) {
            return HappensBefore.releaseWithdrawable(new Object());
        }
        assertEquals(Object.class, type, "a parameter type this test has no value for: add one");
        return new Object();
    }

    /**
     * {@return whether {@code method} is asked here} Not the hooks for the JDK's atomics and handles, for which a {@code null} is a
     * value and {@code HooksOnOddArgumentsMatchTheJdkTest} compares the outcome, nor the three that set up the agent for the JVM.
     */
    private static boolean isAsked(Method method) {
        return !List.of("agentAttachedWith", "setCallback", "clearCallbackIf").contains(method.getName())
                && Arrays.stream(method.getParameterTypes()).noneMatch(type -> type == VarHandle.class
                        || type.getPackageName().equals("java.util.concurrent.atomic"));
    }

    private static boolean takesNull(Parameter parameter) {
        return parameter.getAnnotatedType().isAnnotationPresent(Nullable.class);
    }

    /** Calls {@code method} on a thread of its own, whose clock and locks nobody else sees, and adds what it threw. */
    private static void call(Class<?> type, Method method, List<Integer> nulls, List<String> thrown) throws InterruptedException {
        Thread caller = new Thread(() -> {
            try {
                Parameter[] parameters = method.getParameters();
                Object[] arguments = IntStream.range(0, parameters.length)
                        .mapToObj(i -> nulls.contains(i) ? null : any(parameters[i].getType())).toArray();
                method.invoke(Modifier.isStatic(method.getModifiers()) ? null : type.getConstructor().newInstance(), arguments);
            } catch (InvocationTargetException e) {
                thrown.add(method + " with null for " + nulls + " threw " + e.getCause());
            } catch (ReflectiveOperationException | AssertionError e) {
                thrown.add(method + ": " + e);
            }
        });
        caller.start();
        caller.join();
    }

    @BeforeEach
    void drainWhatIsRecorded() {
        TelemetryRegistry.start();
    }

    @AfterEach
    void stopDraining() {
        TelemetryRegistry.stop();
    }

    @TestFactory
    @DisplayName("each parameter marked @Nullable takes null, alone and together with the others")
    Stream<DynamicTest> everyNullableParameterTakesNull() {
        return Stream.of(HappensBefore.class, HeldLocks.class, AtomicityValidator.class, NonAtomicConcurrentMapUpdateDetector.class,
                        TelemetryRegistry.class)
                .map(type -> DynamicTest.dynamicTest(type.getSimpleName(), () -> takesNullWhereItSays(type)));
    }

    private static void takesNullWhereItSays(Class<?> type) throws InterruptedException {
        List<String> thrown = new ArrayList<>(); // each caller is joined before the next starts
        int calls = 0;
        for (Method method : type.getMethods()) {
            if (method.getDeclaringClass() != type || !isAsked(method)) {
                continue;
            }
            Parameter[] parameters = method.getParameters();
            List<Integer> nullable = IntStream.range(0, parameters.length).filter(i -> takesNull(parameters[i])).boxed().toList();
            for (Integer one : nullable) {
                call(type, method, List.of(one), thrown);
                calls++;
            }
            if (nullable.size() > 1) {
                call(type, method, nullable, thrown);
                calls++;
            }
        }

        assertTrue(calls > 5, "premise: the annotations are read, " + calls + " calls of " + Arrays.toString(type.getMethods()));
        assertEquals(List.of(), thrown);
    }
}
