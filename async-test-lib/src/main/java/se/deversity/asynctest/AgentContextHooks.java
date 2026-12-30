package se.deversity.asynctest;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicLong;
import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.AgentHandOffHooks.HandedTask;
import se.deversity.asynctest.diagnostics.AsyncContextPropagationLossDetector;
import se.deversity.asynctest.diagnostics.ThreadContextClassLoaderLeakDetector;
import se.deversity.asynctest.diagnostics.WeakInstances;

/**
 * The agent feed of {@code ASYNC_CONTEXT_PROPAGATION_LOSS} (#2187): what a task handed to a woven
 * executor, {@code supplyAsync} or {@code runAsync} finds in SLF4J's {@code MDC}, in an
 * {@code InheritableThreadLocal} and in a {@code ScopedValue}, compared with what its submitter had.
 *
 * <p>When the task wrapper is made, on the submitting thread, the MDC map, the value of every
 * {@code InheritableThreadLocal} that thread set through woven code, and the binding of every
 * {@code ScopedValue} a woven {@code where} bound that the thread has bound are recorded as the
 * hand-off. Inside the task, a woven {@code MDC.get}, {@code InheritableThreadLocal.get}, or
 * {@code ScopedValue} {@code get}, {@code isBound}, {@code orElse} or {@code orElseThrow} is recorded
 * as a read of the same key. A key the task wrote itself first ({@code MDC.put}, {@code remove},
 * {@code setContextMap}, {@code clear}, a {@code set} or {@code remove} of the thread-local, or a
 * {@code where} of the scoped value) is
 * no longer judged in that task, so a wrapper that restores the context, or a task that
 * deliberately works for another tenant, stays silent. A plain {@code ThreadLocal} is not judged at
 * all: a per-thread cache read on another thread differs by design.
 *
 * <p>The snapshot costs one MDC copy per submission, taken only while the detector is enabled for
 * the run, which is the copy {@code MDC_CONTEXT_LEAK} already takes at each task's start.
 *
 * @since 1.16.0
 */
@API(status = Status.INTERNAL, since = "1.16.0")
public final class AgentContextHooks {

    /** The prefix of an MDC key in the detector's report. */
    static final String MDC_PREFIX = "MDC ";

    /**
     * The inheritable thread-locals the calling thread set through woven code while the detector
     * was enabled: the ones whose value a task it hands over should see. Weakly held.
     */
    private static final ThreadLocal<@Nullable WeakInstances<Boolean>> INHERITABLES_SET = new ThreadLocal<>();

    /** The report key of each inheritable or scoped value seen, numbered once, so two never share a key. */
    private static final WeakInstances<String> KEYS = new WeakInstances<>();

    /**
     * The {@code ScopedValue}s a woven {@code where} bound while the detector was enabled: the ones
     * a hand-off asks whether its submitter has bound. Weakly held.
     */
    private static final WeakInstances<Boolean> SCOPED_VALUES = new WeakInstances<>();

    private static final AtomicLong NEXT_KEY = new AtomicLong();

    private AgentContextHooks() {
    }

    /** What a task was handed and which keys it has since written itself. */
    static final class Carried {
        /** Keys the task wrote before reading, judged no longer. */
        final Set<String> written = ConcurrentHashMap.newKeySet();
        /** Whether the task replaced or cleared its whole MDC. */
        volatile boolean mdcReplaced;
    }

    /**
     * Records the context the submitting thread has as the hand-off of {@code handed}. Called on
     * the submitting thread when the wrapper is made.
     */
    static void handOff(HandedTask handed) {
        AsyncContextPropagationLossDetector detector = AsyncTestContext.currentAsyncContextPropagationLossDetector();
        if (detector == null) {
            return;
        }
        Map<String, String> mdc = AgentConcurrencyUtilHooks.mdcCopy();
        WeakInstances<Boolean> inheritables = INHERITABLES_SET.get();
        List<Object> scoped = boundScopedValues();
        boolean noMdc = mdc == null || mdc.isEmpty();
        if (noMdc && (inheritables == null || inheritables.isEmpty()) && scoped.isEmpty()) {
            return;
        }
        handed.context = new Carried();
        for (Object value : scoped) {
            detector.recordHandOff(handed, keyOf(value), ScopedValues.boundValue(value));
        }
        if (mdc != null) {
            for (Map.Entry<String, String> e : mdc.entrySet()) {
                detector.recordHandOff(handed, MDC_PREFIX + e.getKey(), e.getValue());
            }
        }
        if (inheritables != null) {
            for (Object local : inheritables.instances()) {
                detector.recordHandOff(handed, keyOf(local), ((ThreadLocal<?>) local).get());
            }
        }
    }

    /**
     * A task the run handed over begins on the calling thread, whose context class loader it should leave as it is
     * (#2326). Inside the loan, so the detector is the submitting run's. Pair with {@link #taskEnds}.
     *
     * @param task what the program handed over, not the wrapper around it
     * @param pool the executor that runs it, {@code null} when it is not known
     */
    static void taskStarts(@Nullable Object task, @Nullable Object pool) {
        ThreadContextClassLoaderLeakDetector detector = AsyncTestContext.currentThreadContextClassLoaderLeakDetector();
        if (detector != null) {
            detector.taskStarts(task, reusesItsThreads(pool));
        }
    }

    /** The end of the task {@link #taskStarts} began, before the loan is returned. */
    static void taskEnds() {
        ThreadContextClassLoaderLeakDetector detector = AsyncTestContext.currentThreadContextClassLoaderLeakDetector();
        if (detector != null) {
            detector.taskEnds();
        }
    }

    /**
     * {@return whether {@code pool} is known to run the next task on the same thread as it is} A pool of a class of the
     * program's own may put the class loader back in an {@code afterExecute}. The common pool does so between most
     * tasks on newer JDKs: of 200 tasks there, 200 left it for the next one on JDK 21, and 19 on JDK 25.
     */
    @SuppressWarnings("ReferenceEquality") // the one common pool
    static boolean reusesItsThreads(@Nullable Object pool) {
        Object runs = EndedPools.endedInto(pool);
        if (runs == null || runs == ForkJoinPool.commonPool()) { // NOPMD CompareObjectsWithEquals - identity
            return false;
        }
        Class<?> type = runs.getClass();
        return type == ThreadPoolExecutor.class || type == ScheduledThreadPoolExecutor.class || type == ForkJoinPool.class
                || AgentConcurrencyUtilHooks.SINGLE_THREAD_WRAPPERS.contains(type.getName()); // it may not be open to us
    }

    /**
     * A woven {@code MDC.get(key)}, called before the get itself.
     *
     * @param key the key the call site reads
     */
    public static void mdcRead(@Nullable String key) {
        HandedTask handed = AgentConcurrencyUtilHooks.RUNNING_HANDED.get();
        Carried carried = handed == null ? null : handed.context;
        if (carried == null || key == null || carried.mdcReplaced) {
            return;
        }
        String name = MDC_PREFIX + key;
        AsyncContextPropagationLossDetector detector = AsyncTestContext.currentAsyncContextPropagationLossDetector();
        if (detector != null && !carried.written.contains(name)) {
            detector.recordRead(handed, name, mdcGet(key));
        }
    }

    /**
     * A woven {@code MDC.put}, {@code putCloseable} or {@code remove} of {@code key}: a task that
     * writes the key itself is no longer judged on it.
     *
     * @param key the key the call site writes
     */
    public static void mdcWritten(@Nullable String key) {
        HandedTask handed = AgentConcurrencyUtilHooks.RUNNING_HANDED.get();
        Carried carried = handed == null ? null : handed.context;
        if (carried != null && key != null) {
            carried.written.add(MDC_PREFIX + key);
        }
    }

    /** A woven {@code MDC.setContextMap} or {@code MDC.clear}: the task set its whole MDC itself. */
    public static void mdcReplaced() {
        HandedTask handed = AgentConcurrencyUtilHooks.RUNNING_HANDED.get();
        Carried carried = handed == null ? null : handed.context;
        if (carried != null) {
            carried.mdcReplaced = true;
        }
    }

    /** {@return the tracked scoped values the calling thread has bound} */
    private static List<Object> boundScopedValues() {
        if (SCOPED_VALUES.isEmpty()) {
            return List.of();
        }
        List<Object> bound = new ArrayList<>();
        for (Object value : SCOPED_VALUES.instances()) {
            if (ScopedValues.boundValue(value) != null) {
                bound.add(value);
            }
        }
        return bound;
    }

    /**
     * A woven {@code ScopedValue.where(value, ...)} or {@code Carrier.where(value, ...)}: the
     * submitting thread may bind it around a hand-off, so hand-offs ask about it; a task that binds
     * it itself is no longer judged on it.
     *
     * @param value the scoped value the call site binds
     */
    public static void scopedValueBound(@Nullable Object value) {
        if (value == null) {
            return;
        }
        HandedTask handed = AgentConcurrencyUtilHooks.RUNNING_HANDED.get();
        Carried carried = handed == null ? null : handed.context;
        if (carried != null) {
            carried.written.add(keyOf(value));
        }
        if (AsyncTestContext.currentAsyncContextPropagationLossDetector() != null) {
            SCOPED_VALUES.put(value, Boolean.TRUE);
        }
    }

    /**
     * A woven {@code get}, {@code isBound}, {@code orElse} or {@code orElseThrow} of a
     * {@code ScopedValue}, called before the call itself.
     *
     * @param value the scoped value the call site reads
     */
    public static void scopedValueRead(@Nullable Object value) {
        HandedTask handed = AgentConcurrencyUtilHooks.RUNNING_HANDED.get();
        Carried carried = handed == null ? null : handed.context;
        if (carried == null || value == null) {
            return;
        }
        String key = keyOf(value);
        AsyncContextPropagationLossDetector detector = AsyncTestContext.currentAsyncContextPropagationLossDetector();
        if (detector != null && !carried.written.contains(key)) {
            detector.recordRead(handed, key, ScopedValues.boundValue(value));
        }
    }

    /**
     * Reads a {@code ScopedValue} reflectively: the library targets Java 21, where the type is a
     * preview API it cannot name. Only a value a woven {@code where} bound ever reaches here, which
     * on 21 needs code compiled with preview features.
     */
    private static final class ScopedValues {

        private static final @Nullable MethodHandle IS_BOUND;
        private static final @Nullable MethodHandle GET;

        static {
            MethodHandle isBound = null;
            MethodHandle get = null;
            try {
                Class<?> type = Class.forName("java.lang.ScopedValue");
                MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                isBound = lookup.findVirtual(type, "isBound", MethodType.methodType(boolean.class))
                        .asType(MethodType.methodType(boolean.class, Object.class));
                get = lookup.findVirtual(type, "get", MethodType.methodType(Object.class))
                        .asType(MethodType.methodType(Object.class, Object.class));
            } catch (ReflectiveOperationException | RuntimeException e) { // NOPMD - no ScopedValue on this JDK: nothing is ever bound
                isBound = null;
                get = null;
            }
            IS_BOUND = isBound;
            GET = get;
        }

        /** {@return what {@code value} is bound to on the calling thread, or {@code null} when it is not} */
        static @Nullable Object boundValue(Object value) {
            MethodHandle isBound = IS_BOUND;
            MethodHandle get = GET;
            if (isBound == null || get == null) {
                return null;
            }
            try {
                return (boolean) isBound.invokeExact(value) ? (Object) get.invokeExact(value) : null;
            } catch (Throwable e) { // NOPMD AvoidCatchingThrowable - a failing read must not fail the task
                return null;
            }
        }
    }

    /** A woven {@code ThreadLocal.get()} that returned {@code value}; only an inheritable one counts. */
    static void threadLocalRead(ThreadLocal<?> local, @Nullable Object value) {
        if (!(local instanceof InheritableThreadLocal)) {
            return;
        }
        HandedTask handed = AgentConcurrencyUtilHooks.RUNNING_HANDED.get();
        Carried carried = handed == null ? null : handed.context;
        if (carried == null) {
            return;
        }
        String key = keyOf(local);
        AsyncContextPropagationLossDetector detector = AsyncTestContext.currentAsyncContextPropagationLossDetector();
        if (detector != null && !carried.written.contains(key)) {
            detector.recordRead(handed, key, value);
        }
    }

    /**
     * A woven {@code ThreadLocal.set}, or a removal when {@code removed}; only an inheritable one counts. The
     * calling thread remembers a set one so the tasks it hands over are judged on it, and a task
     * that writes one itself is no longer judged on it.
     */
    static void threadLocalWritten(ThreadLocal<?> local, boolean removed) {
        if (!(local instanceof InheritableThreadLocal)) {
            return;
        }
        HandedTask handed = AgentConcurrencyUtilHooks.RUNNING_HANDED.get();
        Carried carried = handed == null ? null : handed.context;
        if (carried != null) {
            carried.written.add(keyOf(local));
        }
        WeakInstances<Boolean> set = INHERITABLES_SET.get();
        if (removed) {
            if (set != null) {
                set.remove(local);
            }
            return;
        }
        if (AsyncTestContext.currentAsyncContextPropagationLossDetector() == null) {
            return;
        }
        if (set == null) {
            set = new WeakInstances<>();
            INHERITABLES_SET.set(set);
        }
        set.put(local, Boolean.TRUE);
    }

    /**
     * {@return the report key of an inheritable thread-local or a scoped value: its class and a
     * number given the first time it is seen, never its value}
     */
    static String keyOf(Object local) {
        return KEYS.computeIfAbsent(local, () -> local.getClass().getName() + '#' + NEXT_KEY.incrementAndGet());
    }

    /** {@code MDC.get(key)}, or {@code null} where the backend refuses. */
    private static @Nullable String mdcGet(String key) {
        try {
            return org.slf4j.MDC.get(key);
        } catch (RuntimeException | LinkageError e) { // NOPMD - a broken backend must not fail the task
            return null;
        }
    }
}
