package se.deversity.asynctest;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.AtomicityValidator;
import se.deversity.asynctest.diagnostics.CoroutineCancellationSwallowingDetector;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.UnstructuredCoroutineLeakDetector;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Tells the field rules which coroutine an access is made in (#1007).
 *
 * <p>Every rule here keys an access by its thread, and a coroutine is not a thread: two coroutines
 * on one {@code runBlocking} event loop or single-threaded dispatcher share a thread, so a lost
 * update between them, one reading a field, suspending, and writing it back after the other wrote
 * it, has one owner as far as a thread is concerned and was reported by nothing.
 *
 * <p>Kotlin runs every step of every coroutine through one call: {@code BaseContinuationImpl
 * .resumeWith} calling {@code invokeSuspend}. With {@code fields=true} the agent replaces that
 * call with {@link #coroutineStep}, which marks the step on the thread for its length, in a
 * {@code finally}, and makes the call through a handle. A field access the agent records inside a
 * step goes to the run's {@code AtomicityValidator} with the coroutine and the step
 * ({@link #fieldAccessed}).
 *
 * <p>The coroutine is its outermost {@code Job} that is not a scope: a {@code coroutineScope},
 * {@code withContext} or {@code withTimeout} block runs as a coroutine of its own while its
 * caller waits for it, so it counts as its caller. A {@code launch} or {@code async} child is a
 * coroutine of its own. A continuation without a {@code Job}, a {@code sequence} builder's, and
 * any step run outside a run, is not marked.
 *
 * <p>The same steps settle a caught cancellation (#2192). With {@code fields=true} the agent calls
 * {@link #coroutineCaught} at the start of every handler of a suspend function or lambda that can
 * catch a {@code CancellationException}. When what was caught is one, and the coroutine's own
 * {@code Job} is cancelled, the step then decides: one that throws rethrew it, one that returns,
 * suspended again or finished, went on with its cancellation swallowed, and so did one that catches
 * a second time.
 *
 * @since 1.15.0
 */
@API(status = Status.INTERNAL, since = "1.15.0")
public final class AgentCoroutineHooks {

    private static final String BASE_CONTINUATION = "kotlin.coroutines.jvm.internal.BaseContinuationImpl";
    private static final String CONTINUATION = "kotlin.coroutines.Continuation";

    /** The step running on this thread, {@code null} outside one. */
    private static final ThreadLocal<@Nullable Step> CURRENT = new ThreadLocal<>();

    /**
     * The continuation whose step is running on this thread, {@code null} outside one; marked for
     * every step, named or not, so a call in a non-suspend function the step calls can name its
     * coroutine (#1236).
     */
    private static final ThreadLocal<@Nullable Object> RUNNING = new ThreadLocal<>();

    /** Set once a step has run, so a JVM without Kotlin pays one volatile read per field access. */
    private static volatile boolean stepsSeen;

    /** A caught cancellation the step it was caught in has not settled yet (#2192), {@code null} outside one. */
    private static final ThreadLocal<@Nullable Caught> CAUGHT = new ThreadLocal<>();

    /** Set once a cancellation was caught, so a step pays one volatile read until then. */
    private static volatile boolean catchesSeen;

    /** Issues step numbers; each resumption of a coroutine is a new one. */
    private static final AtomicLong STEPS = new AtomicLong();

    private static final ClassValue<@Nullable Binding> BINDINGS = new ClassValue<>() {
        @Override
        protected @Nullable Binding computeValue(Class<?> type) {
            return bind(type);
        }
    };

    private AgentCoroutineHooks() {
    }

    /** One step: the coroutine, its number, the run it reports to, and the step it interrupted. */
    private record Step(Object coroutine, long number, AtomicityValidator validator,
                        @Nullable Step previous) {
    }

    /**
     * A cancellation caught in the step of {@code continuation}, by the coroutine whose {@code Job} is
     * {@code job}, in the handler {@code where} names for the report.
     */
    private record Caught(Object continuation, Object job, CoroutineCancellationSwallowingDetector detector,
                          String where) {
    }

    /** {@code invokeSuspend} and the {@code Job} reader for one continuation class. */
    private record Binding(MethodHandle invokeSuspend, KotlinMutexes.@Nullable JobReader jobs) {
    }

    /**
     * Replaces {@code invokeSuspend(result)} in {@code BaseContinuationImpl.resumeWith}: runs the
     * step with the coroutine marked on this thread, and returns what it returned.
     *
     * @param continuation the continuation being resumed
     * @param result       the value or failure it is resumed with
     * @return what {@code invokeSuspend} returned, {@code COROUTINE_SUSPENDED} included
     * @throws Throwable whatever {@code invokeSuspend} threw, unchanged
     */
    public static @Nullable Object coroutineStep(Object continuation, @Nullable Object result)
            throws Throwable {
        Binding binding = BINDINGS.get(continuation.getClass());
        if (binding == null) {
            throw new IllegalStateException("no invokeSuspend on " + continuation.getClass().getName());
        }
        Object running = RUNNING.get();
        RUNNING.set(continuation);
        Object returned;
        try {
            returned = runStep(binding, continuation, result);
        } catch (Throwable thrown) { // NOPMD AvoidCatchingThrowable - rethrown unchanged, after the step is settled
            if (catchesSeen) {
                settle(continuation, false);
            }
            throw thrown;
        } finally {
            RUNNING.set(running);
        }
        if (catchesSeen) {
            settle(continuation, true);
        }
        return returned;
    }

    /** Runs one step with its coroutine marked for the field rules. */
    private static @Nullable Object runStep(Binding binding, Object continuation, @Nullable Object result)
            throws Throwable {
        Step previous = CURRENT.get();
            Step step = stepOf(binding, continuation, previous);
        if (step == null) {
            return binding.invokeSuspend().invokeExact(continuation, result);
        }
        stepsSeen = true;
        CURRENT.set(step);
        try {
            return binding.invokeSuspend().invokeExact(continuation, result);
        } finally {
            CURRENT.set(previous);
        }
    }

    /**
     * Called by the agent right after a woven {@code launch} or {@code async} returns (#2193), with
     * the {@code Job} it returned and where it was called. Records nothing without the detector.
     *
     * @param job  what the call returned
     * @param site the class, method and line of the call
     */
    public static void coroutineLaunched(@Nullable Object job, String site) {
        if (job == null) {
            return;
        }
        UnstructuredCoroutineLeakDetector detector = AsyncTestContext.currentUnstructuredCoroutineLeakDetector();
        if (detector != null) {
            detector.recordLaunched(job, site);
        }
    }

    /**
     * Called by the agent at the start of a handler, in a suspend function or lambda, that can catch
     * a {@code CancellationException} (#2192), with what it caught. Records nothing for anything
     * else, outside a coroutine step, or without the detector.
     *
     * @param caught what the handler caught
     * @param where  the class and method the handler is in, which the report names
     */
    public static void coroutineCaught(@Nullable Throwable caught, String where) {
        if (!(caught instanceof CancellationException)) {
            return;
        }
        Object continuation = RUNNING.get();
        if (continuation == null) {
            return;
        }
        CoroutineCancellationSwallowingDetector detector =
                AsyncTestContext.currentCoroutineCancellationSwallowingDetector();
        if (detector == null) {
            return;
        }
        Binding binding = BINDINGS.get(continuation.getClass());
        KotlinMutexes.JobReader jobs = binding == null ? null : binding.jobs();
        List<Object> chain = jobs == null ? List.of() : jobs.waiting(continuation);
        if (!chain.isEmpty()) {
            caughtIn(detector, continuation, chain.get(0), caught, where);
        }
    }

    /**
     * Records a cancellation caught in the step of {@code continuation} by the coroutine whose own
     * {@code Job} is {@code job}, left for the step to settle. A second catch in the same step means
     * the coroutine went on from the first.
     */
    static void caughtIn(CoroutineCancellationSwallowingDetector detector, Object continuation, Object job,
                         Throwable caught, String where) {
        Caught pending = CAUGHT.get();
        if (pending != null && caughtInStep(pending, continuation)) {
            pending.detector().recordContinued(pending.job(), pending.where());
        }
        detector.recordCaught(job, caught);
        catchesSeen = true;
        CAUGHT.set(new Caught(continuation, job, detector, "the code after the handler in " + where));
    }

    /**
     * Settles a cancellation caught in the step of {@code continuation}, once that step ends: it
     * went on when the step returned, and rethrew when the step threw.
     */
    private static void settle(Object continuation, boolean wentOn) {
        Caught pending = CAUGHT.get();
        if (pending == null || !caughtInStep(pending, continuation)) {
            return;
        }
        CAUGHT.remove();
        if (wentOn) {
            pending.detector().recordContinued(pending.job(), pending.where());
        } else {
            pending.detector().recordRethrown(pending.job());
        }
    }

    /** {@return whether {@code pending} was caught in the step of {@code continuation}} */
    @SuppressWarnings("ReferenceEquality") // the step, by identity: a continuation's equals is not its step
    private static boolean caughtInStep(Caught pending, Object continuation) {
        return pending.continuation() == continuation; // NOPMD CompareObjectsWithEquals - the step, by identity
    }



    /**
     * {@return the continuation whose step is running on this thread, or {@code null} outside a
     * step or without {@code fields=true}, which is what weaves the steps} The fallback for a
     * coroutine call made in a non-suspend function, where the weaver finds no continuation in
     * scope (#1236).
     */
    static @Nullable Object runningContinuation() {
        return RUNNING.get();
    }

    /**
     * Hands a field access recorded on this thread to the run's {@code AtomicityValidator} when it
     * is made inside a coroutine step. Called from the agent's field hook; nothing outside a step.
     *
     * @param receiver the object the field belongs to, the declaring class for a static field;
     *                 {@code null} records nothing
     * @param field    combined {@code declaringClass.field} identifier
     * @param isWrite  whether the access writes the field
     */
    public static void fieldAccessed(@Nullable Object receiver, String field, boolean isWrite) {
        if (!stepsSeen || receiver == null) {
            return;
        }
        Step step = CURRENT.get();
        if (step != null) {
            // Sampled here, on the coroutine's own thread, the only place it means anything: an
            // access whose owner's monitor is held is excused like a lock-guarded field (#1574).
            step.validator().recordCoroutineAccess(HappensBefore.fieldKey(receiver, field), field,
                    step.coroutine(), step.number(), isWrite, Thread.holdsLock(receiver));
        }
    }

    /** {@return the step to mark, or {@code null} when the coroutine or the run cannot be named} */
    private static @Nullable Step stepOf(Binding binding, Object continuation, @Nullable Step previous) {
        KotlinMutexes.JobReader jobs = binding.jobs();
        if (jobs == null) {
            return null;
        }
        AsyncTestContext context = AsyncTestContext.agentContext();
        AtomicityValidator validator = context == null ? null : context.sharedAtomicityValidator();
        if (validator == null) {
            return null;
        }
        List<Object> chain = jobs.waiting(continuation);
        if (chain.isEmpty()) {
            return null;
        }
        return new Step(chain.get(chain.size() - 1), STEPS.incrementAndGet(), validator, previous);
    }

    /** {@return the handles for {@code type}, or {@code null} when it is no {@code BaseContinuationImpl}} */
    private static @Nullable Binding bind(Class<?> type) {
        Class<?> base = type;
        while (base != null && !BASE_CONTINUATION.equals(base.getName())) {
            base = base.getSuperclass();
        }
        if (base == null) {
            return null;
        }
        try {
            Method method = base.getDeclaredMethod("invokeSuspend", Object.class);
            method.setAccessible(true);
            MethodHandle invokeSuspend = MethodHandles.lookup().unreflect(method)
                    .asType(MethodType.genericMethodType(2));
            ClassLoader loader = base.getClassLoader();
            KotlinMutexes.JobReader jobs =
                    KotlinMutexes.jobReader(loader, Class.forName(CONTINUATION, false, loader));
            return new Binding(invokeSuspend, jobs);
        } catch (ReflectiveOperationException | RuntimeException e) {
            // The weaver substitutes the call only where the stdlib's module is unnamed or the agent
            // opened its package to this one (#1468), so the method can always be opened; failing
            // here would fail every coroutine.
            throw new IllegalStateException("cannot call invokeSuspend on " + type.getName(), e);
        }
    }
}
