package se.deversity.asynctest;

import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.AgentHandOffHooks.HandedTask;
import se.deversity.asynctest.diagnostics.AsyncContextPropagationLossDetector;

/**
 * The agent feed of {@code ASYNC_CONTEXT_PROPAGATION_LOSS} (#2187): what a task handed to a woven
 * executor, {@code supplyAsync} or {@code runAsync} finds in SLF4J's {@code MDC} and in an
 * {@code InheritableThreadLocal}, compared with what its submitter had.
 *
 * <p>When the task wrapper is made, on the submitting thread, the MDC map and the value of every
 * {@code InheritableThreadLocal} that thread set through woven code are recorded as the hand-off.
 * Inside the task, a woven {@code MDC.get} or {@code InheritableThreadLocal.get} is recorded as a
 * read of the same key. A key the task wrote itself first ({@code MDC.put}, {@code remove},
 * {@code setContextMap}, {@code clear}, or a {@code set} or {@code remove} of the thread-local) is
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
    private static final ThreadLocal<@Nullable Set<ThreadLocal<?>>> INHERITABLES_SET = new ThreadLocal<>();

    /** The report key of each inheritable seen, numbered once, so two never share a key. */
    private static final Map<ThreadLocal<?>, String> KEYS = Collections.synchronizedMap(new WeakHashMap<>());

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
        Set<ThreadLocal<?>> inheritables = INHERITABLES_SET.get();
        boolean noMdc = mdc == null || mdc.isEmpty();
        if (noMdc && (inheritables == null || inheritables.isEmpty())) {
            return;
        }
        handed.context = new Carried();
        if (mdc != null) {
            for (Map.Entry<String, String> e : mdc.entrySet()) {
                detector.recordHandOff(handed, MDC_PREFIX + e.getKey(), e.getValue());
            }
        }
        if (inheritables != null) {
            for (ThreadLocal<?> local : inheritables.toArray(new ThreadLocal<?>[0])) {
                detector.recordHandOff(handed, keyOf(local), local.get());
            }
        }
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
        Set<ThreadLocal<?>> set = INHERITABLES_SET.get();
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
            set = Collections.newSetFromMap(new WeakHashMap<>());
            INHERITABLES_SET.set(set);
        }
        set.add(local);
    }

    /**
     * {@return the report key of an inheritable thread-local: its class and a number given the
     * first time it is seen, never its value}
     */
    static String keyOf(ThreadLocal<?> local) {
        return KEYS.computeIfAbsent(local, l -> l.getClass().getName() + '#' + NEXT_KEY.incrementAndGet());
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
