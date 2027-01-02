package se.deversity.asynctest.telemetry;

import java.lang.reflect.Array;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.DoubleStream;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import se.deversity.asynctest.AgentCollectionHooks;
import se.deversity.asynctest.AgentConcurrencyUtilHooks;
import se.deversity.asynctest.AgentForkJoinHooks;
import se.deversity.asynctest.AgentFutureTaskHooks;
import se.deversity.asynctest.AgentHttpHeadersHooks;
import se.deversity.asynctest.AgentSharedInstanceHooks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A worker of a controlled round that calls a hook takes a step of the schedule there, so a seed can hand the round to
 * another worker between any two calls the agent substitutes (#2315).
 *
 * <p>The agent module reads from the bytecode that each hook can reach a point ({@code SubstitutionHooksArePointsTest}).
 * This calls each one. A hook that lost its point, or returns before it, still records and still delegates, so every
 * other test of it passes, and the schedule runs a check-then-act through it in one turn.
 *
 * <p>The receiver and the arguments are empty, so the call the hook makes for the program fails at once and nothing
 * waits. The step comes before that call, or it would order nothing.
 */
class EveryHookTakesAStepTest {

    /** The hook classes {@code SubstitutionHooksArePointsTest} asks for a point in every hook. */
    private static final List<Class<?>> HOOKS = List.of(AgentCollectionHooks.class, AgentConcurrencyUtilHooks.class,
            AgentForkJoinHooks.class, AgentFutureTaskHooks.class, AgentHttpHeadersHooks.class, AgentSharedInstanceHooks.class);

    /**
     * Hooks that stand in for no operation of the program. Each notes something about a call whose own hook is the point, or
     * runs where the JDK calls, and not the code under test.
     */
    private static final Set<String> NO_OPERATION = Set.of(
            "adapt", "adaptInterruptible", "atomicIncremented", "atomicObserved", "atomicPublished", "atomicRead", "atomicReferenceStored",
            "atomicReplaced", "atomicStored", "atomicSwapped", "awaitResultTested", "collecting", "completionStarting", "computeEnded",
            "computeStarting", "counterAdded", "counterSwapped", "decorateTaskWoven", "execEnded", "executorsCallable", "fieldCounterAdded",
            "fieldCounterSwapped", "flagLoaded", "flagStored", "futureTaskDone", "longCounterAdded",
            "longCounterSwapped", "longFieldCounterAdded", "longFieldCounterSwapped", "offerResultDiscarded",
            "partEnded", "polled", "poolSuperCallsWoven", "poolTask", "poolTaskOverrideWoven", "poolTerminating",
            "queueBehindView", "refusing", "rejectionHandlerMade", "resultAsked", "resultStarting", "settled", "superClose", "superExecute", "superQueueOffer",
            "superQueuePut", "superRemove", "superShutdown", "superShutdownNow", "superTaskCancel", "superTaskRun",
            "superThreadInterrupt", "superThreadRun", "timerTaskEnded", "timerTaskStarting", "tookFrom",
            "updaterIncremented", "updaterRead", "updaterStored", "updaterSwapped");

    @Test
    @DisplayName("every hook that stands in for a call takes a step of the round before it makes that call")
    void everyHookTakesAStep() throws Exception {
        List<String> without = new ArrayList<>();
        Set<String> exempt = new HashSet<>();
        int checked = 0;
        ControlledSchedule round = ControlledSchedule.open(1, 1L);
        round.enter(0);
        try {
            for (Class<?> hooks : HOOKS) {
                for (Method hook : hooks.getDeclaredMethods()) {
                    if (!Modifier.isPublic(hook.getModifiers()) || !Modifier.isStatic(hook.getModifiers())
                            || hook.isSynthetic()) {
                        continue;
                    }
                    checked++;
                    long before = round.summary().steps();
                    String outcome = call(hook);
                    if (round.summary().steps() != before) {
                        continue;
                    }
                    exempt.add(hook.getName());
                    if (!NO_OPERATION.contains(hook.getName())) {
                        without.add(hooks.getSimpleName() + "." + hook.getName() + List.of(hook.getParameterTypes()) + " "
                                + outcome);
                    }
                }
            }
        } finally {
            round.leave();
            round.close();
        }
        assertTrue(checked > 700, "only " + checked + " hooks were called; the scan no longer finds them");
        assertTrue(without.isEmpty(), "these hooks took no step; add ControlledSchedule.point() before the call they make for"
                + " the program, or name one that stands in for no call in NO_OPERATION:\n" + String.join("\n", without));
        assertEquals(NO_OPERATION, exempt, "NO_OPERATION names a hook that takes a step, or that is gone");
    }

    private static String call(Method hook) throws IllegalAccessException {
        Class<?>[] types = hook.getParameterTypes();
        Object[] arguments = new Object[types.length];
        Object bulk = types.length == 0 ? null : bulkReceiver(types[0]);
        for (int i = 0; i < types.length; i++) {
            arguments[i] = i == 0 && bulk != null ? bulk
                    : bulk != null && types[i].isInterface() ? callback(types[i]) : empty(types[i]);
        }
        try {
            hook.invoke(null, arguments);
            return "returned";
        } catch (InvocationTargetException e) {
            return "threw " + e.getCause();
        }
    }

    /** {@return a receiver without elements for a bulk operation, whose hook checks its callbacks first, or null for another} */
    private static Object bulkReceiver(Class<?> type) {
        if (type == Stream.class) {
            return Stream.empty();
        } else if (type == IntStream.class) {
            return IntStream.empty();
        } else if (type == LongStream.class) {
            return LongStream.empty();
        } else if (type == DoubleStream.class) {
            return DoubleStream.empty();
        } else if (type == ConcurrentHashMap.class) {
            return new ConcurrentHashMap<>();
        }
        return type.isArray() ? Array.newInstance(type.getComponentType(), 0) : null;
    }

    private static Object callback(Class<?> type) {
        return Proxy.newProxyInstance(EveryHookTakesAStepTest.class.getClassLoader(), new Class<?>[] {type},
                (proxy, method, arguments) -> empty(method.getReturnType()));
    }

    private static Object empty(Class<?> type) {
        return type.isPrimitive() && type != void.class ? Array.get(Array.newInstance(type, 1), 0) : null;
    }
}
