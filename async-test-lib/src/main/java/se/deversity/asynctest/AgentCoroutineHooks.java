package se.deversity.asynctest;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.AtomicityValidator;
import se.deversity.asynctest.diagnostics.CoroutineCancellationSwallowingDetector;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.KotlinFlowAndChannelConcurrencyDetector;
import se.deversity.asynctest.diagnostics.UnstructuredCoroutineLeakDetector;
import se.deversity.asynctest.telemetry.ClassInitHooks;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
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
 * any step run outside a run, is not marked. A step on a thread no run owns, one of kotlinx's shared
 * {@code Dispatchers.Default} or {@code IO} workers, is lent the run its coroutine, or the nearest
 * ancestor of it, was started from or stepped in on a run's thread, or the run whose thread a
 * {@code runBlocking} coroutine blocks (#2202), and is then marked as on that run's own threads.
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

    /**
     * The woven emit, send and receive calls that returned {@code COROUTINE_SUSPENDED}, by the
     * continuation they were made with (#2194). The next step of that continuation, resumed with a
     * value or a failure, is where the call returns, so it ends the wait. Weak keys, and a
     * {@link Wait} reaches nothing strongly, so a coroutine that never resumes is not kept.
     */
    private static final Map<Object, Wait> WAITS = Collections.synchronizedMap(new WeakHashMap<>());

    /** Set once a call was followed into a suspension, so a step pays one volatile read until then. */
    private static volatile boolean waitsSeen;

    /** The {@code op} a {@link Wait} in {@code emit} carries. */
    private static final String EMIT = "emit";

    /**
     * The run each coroutine was launched or stepped in, by the coroutine's own {@code Job}, for a step
     * resumed on a thread no run owns: one of kotlinx's shared {@code Dispatchers.Default} or
     * {@code IO} workers (#2202). Weak keys and a weakly held run, so neither a finished coroutine nor
     * a run that has ended is kept.
     */
    private static final Map<Object, WeakReference<AsyncTestContext>> ROOT_RUNS =
            Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * What {@link #ROOT_RUNS} holds for a coroutine a static initializer started, and for what such a
     * coroutine starts: it lives as long as its class, and the run only happened to touch the class
     * first (#2205 review). Never a run, so nothing is lent for it.
     */
    private static final WeakReference<AsyncTestContext> OF_ITS_CLASS = new WeakReference<>(null);

    /** Set once a coroutine was marked {@link #OF_ITS_CLASS}, so other calls pay one volatile read until then. */
    private static volatile boolean classCoroutinesSeen;

    /** Set once a step ran through the hook: with {@code fields=true}, a launch names its launcher by the step. */
    private static volatile boolean stepsWoven;

    /**
     * Per thread, the coroutine whose start was seen last, and whether it may be a run's: the launch hook
     * of the same coroutine follows on the same thread, and need not walk the stack a second time.
     */
    private static final ThreadLocal<Started> LAST_STARTED = ThreadLocal.withInitial(Started::new);

    /** A coroutine whose start a thread saw, held weakly. */
    private static final class Started {
        private WeakReference<@Nullable Object> coroutine = new WeakReference<>(null);
        private boolean aRuns;

        void set(Object started, boolean mayBeARuns) {
            coroutine = new WeakReference<>(started);
            aRuns = mayBeARuns;
        }

        @SuppressWarnings("ReferenceEquality") // the coroutine, by identity
        boolean was(Object launched) {
            return coroutine.get() == launched; // NOPMD CompareObjectsWithEquals - identity
        }
    }

    /** Set once a coroutine was remembered, so a step on a thread no run owns pays one volatile read until then. */
    private static volatile boolean rootsSeen;

    /**
     * Each run thread that entered {@code runBlocking}, with its run (#2202 review): a
     * {@code runBlocking(Dispatchers.Default)} body steps only on workers while its caller blocks,
     * so its coroutine is found through the thread it blocks. Weak keys and a weakly held run.
     */
    private static final Map<Thread, WeakReference<AsyncTestContext>> BLOCKED_RUNS =
            Collections.synchronizedMap(new WeakHashMap<>());

    /** kotlinx's {@code BlockingCoroutine.blockedThread}, read where the class can be opened; empty elsewhere. */
    private static final ClassValue<Optional<MethodHandle>> BLOCKED_THREAD = new ClassValue<>() {
        @Override
        protected Optional<MethodHandle> computeValue(Class<?> type) {
            if (!"kotlinx.coroutines.BlockingCoroutine".equals(type.getName())) {
                return Optional.empty();
            }
            try {
                Field field = type.getDeclaredField("blockedThread");
                field.setAccessible(true);
                return Optional.of(MethodHandles.lookup().unreflectGetter(field)
                        .asType(MethodType.methodType(Object.class, Object.class)));
            } catch (ReflectiveOperationException | RuntimeException closed) { // NOPMD - a named kotlinx not opened: its body is not followed
                return Optional.empty();
            }
        }
    };

    /** {@code getParent()} of each kotlinx {@code Job} class, for a launch no woven step names the launcher of (#2214). */
    private static final ClassValue<Optional<MethodHandle>> JOB_PARENT = new ClassValue<>() {
        @Override
        protected Optional<MethodHandle> computeValue(Class<?> type) {
            return Optional.ofNullable(KotlinMutexes.jobParent(type));
        }
    };

    /** The most parents walked to find a coroutine a run, or a class, was remembered for. */
    private static final int MAX_ANCESTORS = 64;

    /**
     * Per thread, the coroutine it last remembered or was lent for, and the run, so neither a run's
     * thread nor a worker reads the shared map again while it keeps stepping one coroutine.
     */
    private static final ThreadLocal<Remembered> LAST_ROOT = ThreadLocal.withInitial(Remembered::new);

    /** A coroutine a thread remembered, and the run it remembered it for; both held weakly. */
    private static final class Remembered {
        private WeakReference<@Nullable Object> root = new WeakReference<>(null);
        private WeakReference<AsyncTestContext> run = new WeakReference<>(null);

        /** {@return the run remembered for {@code coroutine} on this thread, or {@code null}} */
        @SuppressWarnings("ReferenceEquality") // the coroutine, by identity
        @Nullable AsyncTestContext runOf(Object coroutine) {
            return root.get() == coroutine ? run.get() : null; // NOPMD CompareObjectsWithEquals - identity
        }

        void set(Object coroutine, WeakReference<AsyncTestContext> owner) {
            root = new WeakReference<>(coroutine);
            run = owner;
        }
    }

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

    /**
     * A coroutine inside a woven {@code emit}, {@code send} or {@code receive} (#2194): the run's
     * detector, the collector or channel, the operation, and for an emit the emitter its start named.
     * Held weakly, since the channel's own waiter queue holds the continuation this is keyed by.
     */
    private static final class Wait {
        private final WeakReference<KotlinFlowAndChannelConcurrencyDetector> detector;
        private final WeakReference<Object> target;
        private final String op;
        private final WeakReference<Object> emitter;

        Wait(KotlinFlowAndChannelConcurrencyDetector detector, Object target, String op, Object emitter) {
            this.detector = new WeakReference<>(detector);
            this.target = new WeakReference<>(target);
            this.op = op;
            this.emitter = new WeakReference<>(emitter);
        }

        /** The call returned: tells the detector the coroutine left it. */
        void end() {
            KotlinFlowAndChannelConcurrencyDetector d = detector.get();
            Object on = target.get();
            if (d == null || on == null) {
                return;
            }
            if (EMIT.equals(op)) {
                Object who = emitter.get();
                if (who != null) {
                    d.recordEmitEnd(on, who);
                }
            } else {
                d.recordChannelWaitEnd(on, op);
            }
        }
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
        AsyncTestContext lent = lentRun(binding, continuation);
        if (lent == null) {
            return step(binding, continuation, result);
        }
        AsyncTestContext before = AsyncTestContext.lend(lent);
        try {
            return step(binding, continuation, result);
        } finally {
            AsyncTestContext.restoreLent(before);
        }
    }

    /**
     * {@return the run to lend this thread for one step of {@code continuation}, or {@code null}}
     * (#2202). A coroutine stepped on a thread a run owns is remembered for that run, and nothing is
     * lent; one stepped on a thread no run owns, a kotlinx {@code Dispatchers.Default} or {@code IO}
     * worker, is lent the run it was remembered for, as a pool thread is lent the run that handed it
     * a task, unless that run's analysis has started.
     */
    private static @Nullable AsyncTestContext lentRun(Binding binding, Object continuation) {
        KotlinMutexes.JobReader jobs = binding.jobs();
        if (jobs == null) {
            return null;
        }
        AsyncTestContext context = AsyncTestContext.agentContext();
        if (context != null) {
            Object root = jobs.root(continuation);
            if (root != null) {
                rememberOnThread(root, context);
            }
            return null;
        }
        if (!rootsSeen) {
            return null;
        }
        Object root = jobs.root(continuation);
        if (root == null) {
            return null;
        }
        Remembered last = LAST_ROOT.get();
        AsyncTestContext remembered = last.runOf(root);
        if (remembered == null || remembered.isAnalysed()) {
            WeakReference<AsyncTestContext> found = runOf(jobs, root);
            remembered = null;
            if (found != null) {
                remembered = found.get();
                if (remembered != null) {
                    last.set(root, found);
                }
            }
        }
        return remembered == null || remembered.isAnalysed() ? null : remembered;
    }

    /**
     * {@return the live run {@code root} or its nearest remembered ancestor belongs to}, {@link
     * #OF_ITS_CLASS} for a class's own, or {@code null} when neither is known.
     * Where kotlinx's start is not woven (#2205), an ancestor covers a child whose first step on a
     * worker beats the launch hook, which runs only after {@code launch} has dispatched it (#2202
     * review); a {@code runBlocking} coroutine is found
     * through the run thread it blocks.
     */
    private static @Nullable WeakReference<AsyncTestContext> runOf(KotlinMutexes.JobReader jobs, Object root) {
        Object job = root;
        for (int depth = 0; job != null && depth < MAX_ANCESTORS; depth++) {
            WeakReference<AsyncTestContext> run = ROOT_RUNS.get(job);
            if (run == OF_ITS_CLASS || isLive(run)) { // NOPMD CompareObjectsWithEquals - one marker
                return run;
            }
            Optional<MethodHandle> blocked = BLOCKED_THREAD.get(job.getClass());
            if (blocked.isPresent()) {
                run = BLOCKED_RUNS.get(read(blocked.get(), job));
                if (isLive(run)) {
                    return run;
                }
            }
            job = jobs.parentOf(job);
        }
        return null;
    }

    /** {@return whether {@code run} can still be lent}: one already analysed hides no ancestor of another run's. */
    private static boolean isLive(@Nullable WeakReference<AsyncTestContext> run) {
        AsyncTestContext context = run == null ? null : run.get();
        return context != null && !context.isAnalysed();
    }

    /** {@return what {@code getter} reads from {@code job}, or {@code null} when it cannot be read} */
    private static @Nullable Object read(MethodHandle getter, Object job) {
        try {
            return (Object) getter.invokeExact(job);
        } catch (Throwable unreadable) { // NOPMD AvoidCatchingThrowable - an unreadable field follows nothing
            return null;
        }
    }

    /**
     * Remembers {@code root} for {@code context}, unless this thread already did, or another live
     * run already owns it: the run that launched a coroutine keeps it when a thread another run
     * spawned steps it (#2202 review).
     */
    private static void rememberOnThread(Object root, AsyncTestContext context) {
        Remembered last = LAST_ROOT.get();
        AsyncTestContext known = last.runOf(root);
        if (known != null && !known.isAnalysed()) {
            return;
        }
        if (ClassInitHooks.inside()) {
            return; // a class's own, stepped inside launch before the hook after it can mark it
        }
        WeakReference<AsyncTestContext> owner = ROOT_RUNS.get(root);
        if (owner == OF_ITS_CLASS) { // NOPMD CompareObjectsWithEquals - one marker
            return;
        }
        AsyncTestContext owning = owner == null ? null : owner.get();
        if (owner == null || owning == null || owning.isAnalysed()) {
            owner = new WeakReference<>(context);
            ROOT_RUNS.put(root, owner);
            rootsSeen = true;
        }
        last.set(root, owner);
    }

    /**
     * Remembers the calling run thread as blocked in a {@code runBlocking} for {@code context}
     * (#2202 review), from the hook woven before the call, so a body dispatched to a shared worker is
     * lent the run.
     *
     * @param context the run the calling thread works for
     */
    static void blockingIn(AsyncTestContext context) {
        BLOCKED_RUNS.put(Thread.currentThread(), new WeakReference<>(context));
        rootsSeen = true;
    }

    /** For a test that needs the launch hook as it is without {@code fields=true}, whatever ran before it. */
    static void stepsWoven(boolean woven) {
        stepsWoven = woven;
    }

    /** Runs one step: ends a suspended call it resumes, marks the continuation, settles a caught cancellation. */
    private static @Nullable Object step(Binding binding, Object continuation, @Nullable Object result)
            throws Throwable {
        if (!stepsWoven) {
            stepsWoven = true;
        }
        if (waitsSeen) {
            Wait wait = WAITS.remove(continuation);
            if (wait != null) {
                wait.end();
            }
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
     * Replaces {@code FlowCollector.emit(value, continuation)} (#2194). With the detector, the
     * emitting coroutine is recorded inside {@code emit} from the call until it returns: at once,
     * or, when it suspended, at the next step of {@code continuation}. Two coroutines inside one
     * collector's emit at once is the finding. The call is made unchanged through a handle.
     *
     * @param collector    the receiver
     * @param value        the value emitted
     * @param continuation the calling coroutine's continuation
     * @return what {@code emit} returned, {@code COROUTINE_SUSPENDED} included
     * @throws Throwable whatever {@code emit} threw, unchanged
     */
    public static @Nullable Object flowEmit(Object collector, @Nullable Object value, Object continuation)
            throws Throwable {
        MethodHandle emit = KotlinChannels.emit(collector);
        KotlinFlowAndChannelConcurrencyDetector detector = detectorFor(continuation);
        if (detector == null) {
            return emit.invokeExact(collector, value, continuation);
        }
        Object emitter = emitterOf(continuation);
        detector.recordEmitStart(collector, emitter);
        Wait wait = new Wait(detector, collector, EMIT, emitter);
        boolean followed = follow(continuation, wait);
        Object result;
        try {
            result = emit.invokeExact(collector, value, continuation);
        } catch (Throwable thrown) { // NOPMD AvoidCatchingThrowable - rethrown unchanged once the wait ended
            ended(continuation, wait, followed);
            throw thrown;
        }
        if (!followed || !KotlinMutexes.suspended(result)) {
            ended(continuation, wait, followed);
        }
        return result;
    }

    /**
     * Replaces {@code SendChannel.send(element, continuation)} (#2194). With the detector, the
     * coroutine is counted inside {@code send} on the channel until the call returns, at once or at
     * the next step of {@code continuation}; one still inside when the run ends, on a channel nobody
     * closed or cancelled, is the finding. The call is made unchanged through a handle.
     *
     * @param channel      the receiver
     * @param element      the element sent
     * @param continuation the calling coroutine's continuation
     * @return what {@code send} returned, {@code COROUTINE_SUSPENDED} included
     * @throws Throwable whatever {@code send} threw, unchanged
     */
    public static @Nullable Object channelSend(Object channel, @Nullable Object element, Object continuation)
            throws Throwable {
        MethodHandle send = KotlinChannels.sending(channel).send();
        KotlinFlowAndChannelConcurrencyDetector detector = detectorFor(continuation);
        if (detector == null) {
            return send.invokeExact(channel, element, continuation);
        }
        detector.recordChannelWaitStart(channel, "send");
        Wait wait = new Wait(detector, channel, "send", channel);
        boolean followed = follow(continuation, wait);
        Object result;
        try {
            result = send.invokeExact(channel, element, continuation);
        } catch (Throwable thrown) { // NOPMD AvoidCatchingThrowable - rethrown unchanged once the wait ended
            ended(continuation, wait, followed);
            throw thrown;
        }
        if (!followed || !KotlinMutexes.suspended(result)) {
            ended(continuation, wait, followed);
        }
        return result;
    }

    /**
     * Replaces {@code ReceiveChannel.receive(continuation)} (#2194), as {@link #channelSend}.
     *
     * @param channel      the receiver
     * @param continuation the calling coroutine's continuation
     * @return what {@code receive} returned, {@code COROUTINE_SUSPENDED} included
     * @throws Throwable whatever {@code receive} threw, unchanged
     */
    public static @Nullable Object channelReceive(Object channel, Object continuation) throws Throwable {
        MethodHandle receive = KotlinChannels.receiving(channel).receive();
        KotlinFlowAndChannelConcurrencyDetector detector = detectorFor(continuation);
        if (detector == null) {
            return receive.invokeExact(channel, continuation);
        }
        detector.recordChannelWaitStart(channel, "receive");
        Wait wait = new Wait(detector, channel, "receive", channel);
        boolean followed = follow(continuation, wait);
        Object result;
        try {
            result = receive.invokeExact(channel, continuation);
        } catch (Throwable thrown) { // NOPMD AvoidCatchingThrowable - rethrown unchanged once the wait ended
            ended(continuation, wait, followed);
            throw thrown;
        }
        if (!followed || !KotlinMutexes.suspended(result)) {
            ended(continuation, wait, followed);
        }
        return result;
    }

    /**
     * Replaces {@code SendChannel.close(cause)} (#2194): the channel is recorded closed, so its
     * waiters are not a finding, and the call is made unchanged.
     *
     * @param channel the receiver
     * @param cause   the cause, or {@code null}
     * @return what {@code close} returned
     * @throws Throwable whatever {@code close} threw, unchanged
     */
    public static boolean channelClose(Object channel, @Nullable Object cause) throws Throwable {
        closing(channel);
        return (boolean) KotlinChannels.sending(channel).close().invokeExact(channel, cause);
    }

    /**
     * Replaces {@code SendChannel.close$default}, the call a bare {@code close()} compiles to, as
     * {@link #channelClose}.
     *
     * @param channel the receiver
     * @param cause   the cause as passed
     * @param mask    which parameters the call site left to their defaults
     * @param marker  always {@code null} from a compiled call site
     * @return what {@code close} returned
     * @throws Throwable whatever the bridge threw, unchanged
     */
    public static boolean channelCloseDefault(Object channel, @Nullable Object cause, int mask,
                                              @Nullable Object marker) throws Throwable {
        closing(channel);
        return (boolean) KotlinChannels.sending(channel).closeDefault().invokeExact(channel, cause, mask, marker);
    }

    /**
     * Replaces {@code ReceiveChannel.cancel(cause)} (#2194), as {@link #channelClose}.
     *
     * @param channel the receiver
     * @param cause   the cause, or {@code null}
     * @throws Throwable whatever {@code cancel} threw, unchanged
     */
    public static void channelCancel(Object channel, @Nullable Object cause) throws Throwable {
        closing(channel);
        KotlinChannels.receiving(channel).cancel().invokeExact(channel, cause);
    }

    /**
     * Replaces {@code ReceiveChannel.cancel$default}, the call a bare {@code cancel()} compiles to,
     * as {@link #channelClose}.
     *
     * @param channel the receiver
     * @param cause   the cause as passed
     * @param mask    which parameters the call site left to their defaults
     * @param marker  always {@code null} from a compiled call site
     * @throws Throwable whatever the bridge threw, unchanged
     */
    public static void channelCancelDefault(Object channel, @Nullable Object cause, int mask,
                                            @Nullable Object marker) throws Throwable {
        closing(channel);
        KotlinChannels.receiving(channel).cancelDefault().invokeExact(channel, cause, mask, marker);
    }

    private static void closing(Object channel) {
        KotlinFlowAndChannelConcurrencyDetector detector =
                AsyncTestContext.currentKotlinFlowAndChannelConcurrencyDetector();
        if (detector != null) {
            detector.recordChannelClosed(channel);
        }
    }

    /** {@return the emitting coroutine's {@code Job}, or the calling thread where it has none} */
    private static Object emitterOf(Object continuation) {
        Binding binding = BINDINGS.get(continuation.getClass());
        KotlinMutexes.JobReader jobs = binding == null ? null : binding.jobs();
        Object job = jobs == null ? null : jobs.job(continuation);
        return job != null ? job : Thread.currentThread();
    }

    /**
     * Registers {@code wait} for the next step of {@code continuation}, before the call is made, so
     * a resumption on another thread that runs before the call returns still ends it. Only a call
     * made inside a woven step, with a {@code BaseContinuationImpl}, is followed: no step would
     * follow anything else, and the wait then ends when the call returns.
     *
     * @return whether the wait was registered
     */
    private static boolean follow(Object continuation, Wait wait) {
        if (RUNNING.get() == null || BINDINGS.get(continuation.getClass()) == null) {
            return false;
        }
        waitsSeen = true;
        Wait stale = WAITS.put(continuation, wait);
        if (stale != null) {
            // A continuation waits in one call at a time: one still here is over.
            stale.end();
        }
        return true;
    }

    /** Ends {@code wait} unless the step of {@code continuation} already did. */
    private static void ended(Object continuation, Wait wait, boolean followed) {
        if (!followed || WAITS.remove(continuation, wait)) {
            wait.end();
        }
    }

    /**
     * Called by the agent at the entry of kotlinx's {@code AbstractCoroutine.start}, on the thread
     * building the coroutine and before any dispatcher has it (#2205): the coroutine is remembered for
     * that thread's run, so even a first step on a shared worker is lent it. Every kotlinx builder
     * comes through there, also the ones kotlinx calls itself, such as {@code launchIn} or the
     * producer of a {@code flowOn}; a {@code LAZY} coroutine does when it is built, not when it is
     * first needed. A thread no run owns or lent records nothing,
     * unless it is in a static initializer: the coroutine is then its class's. Walks the thread's stack.
     *
     * @param coroutine the coroutine about to start, which is its own {@code Job}
     */
    public static void coroutineStarting(@Nullable Object coroutine) {
        if (coroutine != null) {
            LAST_STARTED.get().set(coroutine, remember(coroutine));
        }
    }

    /**
     * Remembers {@code coroutine} for the calling thread's run, if it has one, or as {@link
     * #OF_ITS_CLASS}, whichever run this is or none. Walks the calling thread's stack.
     *
     * @return whether it may be a run's, {@code false} for a class's own
     */
    private static boolean remember(Object coroutine) {
        if (ClassInitHooks.inside() || isOfItsClass(RUNNING.get()) || inUnwovenInitializer()) {
            markOfItsClass(coroutine);
            return false;
        }
        AsyncTestContext context = AsyncTestContext.agentContext();
        if (context != null) {
            ROOT_RUNS.put(coroutine, new WeakReference<>(context));
            rootsSeen = true;
        }
        return true;
    }

    private static void markOfItsClass(Object coroutine) {
        ROOT_RUNS.put(coroutine, OF_ITS_CLASS);
        // A first step inside the launch may have noted the run on this thread already.
        LAST_ROOT.get().set(coroutine, OF_ITS_CLASS);
        classCoroutinesSeen = true;
    }

    /**
     * {@return whether the calling thread is in a static initializer, read off its stack} {@link
     * ClassInitHooks} knows only of woven ones: none without {@code fields=true}, and none outside
     * {@code includes=} with it.
     */
    private static boolean inUnwovenInitializer() {
        return StackWalker.getInstance().walk(frames ->
                frames.anyMatch(frame -> "<clinit>".equals(frame.getMethodName())));
    }

    /** {@return whether the coroutine of {@code continuation} is {@link #OF_ITS_CLASS}} */
    private static boolean isOfItsClass(@Nullable Object continuation) {
        if (!classCoroutinesSeen || continuation == null) {
            return false;
        }
        Binding binding = BINDINGS.get(continuation.getClass());
        KotlinMutexes.JobReader jobs = binding == null ? null : binding.jobs();
        if (jobs == null) {
            return false;
        }
        Object root = jobs.root(continuation);
        // This thread's own note first: a run's coroutines must not meet on the shared map for each call.
        return root != null && LAST_ROOT.get().runOf(root) == null
                && runOf(jobs, root) == OF_ITS_CLASS; // NOPMD CompareObjectsWithEquals - one marker
    }

    /** {@return the flow and channel detector for a call by {@code continuation}'s coroutine}; none for a class's own. */
    private static @Nullable KotlinFlowAndChannelConcurrencyDetector detectorFor(Object continuation) {
        KotlinFlowAndChannelConcurrencyDetector detector =
                AsyncTestContext.currentKotlinFlowAndChannelConcurrencyDetector();
        return detector == null || ClassInitHooks.inside() || isOfItsClass(continuation) ? null : detector;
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
        // What a class's own coroutine launches later, in another test's run, is recognised by its
        // parents (#2214), or by the step it is launched in where steps are woven.
        if (!stepsWoven && isBelowAClassesOwn(job)) {
            markOfItsClass(job);
            return;
        }
        // The start of this coroutine already remembered it, before any worker could step it (#2205).
        // Where kotlinx's own start could not be woven, or a coroutine started inside this one's first
        // step came after it, it is remembered here, on the launching thread, so that a step on a
        // shared dispatcher's worker is lent the run that launched it (#2202).
        Started last = LAST_STARTED.get();
        if (last.was(job) ? last.aRuns : remember(job)) {
            UnstructuredCoroutineLeakDetector detector =
                    AsyncTestContext.currentUnstructuredCoroutineLeakDetector();
            if (detector != null) {
                detector.recordLaunched(job, site);
            }
        }
    }

    /**
     * {@return whether an ancestor of {@code job} is {@link #OF_ITS_CLASS}} Without {@code fields=true}
     * no step says which coroutine a launch came from, but a child's {@code Job} names its parent
     * (#2214). kotlinx ends a child with its parent, so such a job lives no longer than the class's own.
     */
    private static boolean isBelowAClassesOwn(Object job) {
        if (!classCoroutinesSeen) {
            return false;
        }
        Object ancestor = job;
        for (int depth = 0; depth < MAX_ANCESTORS; depth++) {
            Optional<MethodHandle> parent = JOB_PARENT.get(ancestor.getClass());
            ancestor = parent.isEmpty() ? null : read(parent.get(), ancestor);
            if (ancestor == null) {
                return false;
            }
            if (ROOT_RUNS.get(ancestor) == OF_ITS_CLASS) { // NOPMD CompareObjectsWithEquals - one marker
                return true;
            }
        }
        return false;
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
