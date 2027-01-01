package se.deversity.asynctest;

import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadFactory;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.diagnostics.AlienCallUnderLockDetector;
import se.deversity.asynctest.diagnostics.DaemonThreadHygieneDetector;
import se.deversity.asynctest.diagnostics.InterruptMonitor;
import se.deversity.asynctest.diagnostics.InterruptSwallowingDetector;
import se.deversity.asynctest.diagnostics.ThreadLeakDetector;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.NonParallelCapableClassLoaderDetector;
import se.deversity.asynctest.diagnostics.ShutdownHookMisuseDetector;
import se.deversity.asynctest.diagnostics.WeakInstances;
import se.deversity.asynctest.diagnostics.ThreadContextClassLoaderLeakDetector;
import se.deversity.asynctest.telemetry.ControlledSchedule;
import se.deversity.asynctest.telemetry.Perturbation;
import se.deversity.asynctest.telemetry.TelemetryRegistry;
import se.deversity.vibetags.annotations.AIContract;

/**
 * Hooks for {@link Thread#start()}, {@link Thread#join()}, {@link Thread#isAlive()} and
 * {@link Thread#setDaemon(boolean)}, for the starts through {@link Thread.Builder#start} and
 * {@link Thread#startVirtualThread}, for a platform builder's {@code daemon} decision,
 * {@link Thread.Builder#unstarted} and {@link Thread.Builder#factory}, and for a thread
 * constructed in woven code, making thread starts, joins and explicit daemon decisions visible to
 * detectors.
 *
 * <h2>Why these need the agent</h2>
 *
 * <p>A platform thread inherits the daemon flag of the thread that created it. The runner's
 * workers are daemon threads in both platform and virtual modes (#479), so a thread constructed
 * inside a test body is daemon whether or not the body called {@code setDaemon(true)}, and
 * {@link Thread#isDaemon()} cannot tell the two apart. That left
 * {@link DaemonThreadHygieneDetector} and
 * {@link se.deversity.asynctest.diagnostics.ThreadFactoryDetector} nothing to judge for such a
 * thread (#731). Woven, these hooks record the decision itself rather than the flag.
 *
 * <h2>What counts as a decision</h2>
 *
 * <p>A {@code setDaemon} call in a woven class, or {@code daemon(...)} on a platform
 * {@code Thread.Builder} in a woven class, carried to the threads that builder then makes. The
 * absence of one is only evidence for a thread the agent saw constructed (#737): a
 * {@code new Thread}, a {@code Thread} subclass's constructor, a builder's {@code unstarted} or
 * {@code start}, or a {@code newThread} on a factory a builder's {@code factory()} made (#856), in
 * a woven class. A thread constructed anywhere else, inside the JDK or in a class outside
 * {@code includes=}, may have been decided where nothing watched, so
 * {@link #constructedInWovenCode(Thread)} is {@code false} for it and it is judged by its flag
 * alone. {@link #isThreadWeavingInstalled()} gates every use of the absence of a decision, so
 * without the agent nothing changes.
 *
 * <p>A decision made where nothing is woven, on a thread woven code constructed, shows only when
 * it changed the flag (#856). A new thread takes the flag of the thread constructing it, which is
 * recorded with the construction ({@link #inheritedDaemon(Thread)}); a woven start that finds a
 * different flag, and no woven decision, was preceded by a decision somewhere else, and is judged
 * by that flag. One that confirmed the inherited flag, a {@code setDaemon(true)} in unwoven code on
 * a thread a daemon worker constructed, leaves nothing to see and still reads as no decision.
 *
 * <h2>Ordering</h2>
 *
 * <p>A start and a returned join are the two happens-before edges the Java memory model gives a
 * thread's lifecycle, and both are reported to {@link HappensBefore}: the start as a fork before
 * the thread runs, the join as a join once the thread has finished. A timed join that returned
 * with the thread still alive orders nothing and reports nothing. An {@code isAlive} that returned
 * {@code false} is the same edge as a returned join, since everything a terminated thread did
 * happens before another thread learns that it terminated, so a parent that polls instead of
 * joining is ordered too (#834); one that returned {@code true} orders nothing.
 *
 * @since 1.12.3
 */
@API(status = Status.INTERNAL)
@AIContract(reason = "Called from bytecode the agent rewrites: method names and erased signatures of the hooks ThreadSubstitutionTable.THREAD_ENTRIES substitutes (threadStart, threadJoin, threadIsAlive, threadGetState, threadInterrupt, threadIsInterrupted, threadGroupInterrupt, threadSetDaemon, threadStartVirtual and the builder's threadBuilderStart, threadBuilderDaemon, threadBuilderUnstarted and threadBuilderFactory, and threadFactoryNewThread) and of threadConstructed, which ThreadConstructionWeaver inserts after each thread a woven class constructs, and threadTarget, which it inserts before a new Thread(Runnable) or new Thread(Runnable, String), with or without a leading ThreadGroup, or a new Thread(ThreadGroup, Runnable, String, long), and before a direct Thread subclass's super call to one of those, with the target (#1350, #1401), and of inheritThreadLocalsParked and inheritThreadLocalsUnparked, which it inserts around that hand-over for a new Thread(ThreadGroup, Runnable, String, long, boolean) to set the boolean aside and give it back (#1442), and of interruptSwallowingMethodEntered, which InterruptHandlerWeaver inserts at the start of a method holding an InterruptedException handler that neither rethrows nor restores the flag, and of interruptRetryingMethodEntered and interruptRetryingFlagRestored, which it inserts at the start of a method holding a handler that restores the flag and goes round its loop into the call it caught from, and right after each Thread.currentThread().interrupt() on such a path, or interrupt() on a local slot only ever stored from Thread.currentThread() (#2009, #2118), and of interruptCaught, interruptSetOnThisThread and interruptFlagCleared, which it inserts at the start of each catch of InterruptedException, Exception or Throwable and of each finally with what it caught, before each Thread.currentThread().interrupt() and after each Thread.interrupted() with what it returned (#1964), and of interruptSetOnThread, which it inserts before every other Thread.interrupt() with the receiver (#2098), super.interrupt() included (#2146), and of interruptThroughAMethodReference, which it makes the target of a self::interrupt method reference bound to one thread and which must interrupt that thread (#2118), and of interruptThroughAnUnboundReference, which it makes the target of an unbound Thread::interrupt with the location captured and which must interrupt the thread it is applied to (#2146), and of interruptedThroughAMethodReference, which it makes the target of a Thread::interrupted and which must return what Thread.interrupted() does (#2301), and of interruptCallProtected, which it inserts before each call inside a range a loop-leaving catch of InterruptedException protects (#2117), are matched at weave time, and threadWeavingInstalled and lockWeavingInstalled are invoked by name from AsyncTestAgent after the transformer is installed; none of them can change independently of the agent. Every substituting hook must perform the original call on the receiver, or what the JDK does for it (a builder's start is unstarted then start), and propagate what it throws unchanged; threadFactoryNewThread returns what the factory returned, null included. threadConstructed, threadTarget and the two inheritThreadLocals hooks replace nothing and run inside user constructors, so they perform no call and must not throw, and inheritThreadLocalsUnparked must return exactly what inheritThreadLocalsParked was given; interruptSwallowingMethodEntered and interruptRetryingMethodEntered replace nothing either, run on every entry of the method they were inserted into, and must cost one set lookup once a run has seen their locations; interruptRetryingFlagRestored replaces nothing and must not throw, nor may the three #1964 hooks, which run on every catch, restore and clear in woven code, nor interruptSetOnThread, which runs on every interrupt() of a thread and must cost one comparison when the receiver is another thread, nor interruptCallProtected, which runs before every call a loop-leaving catch protects and must cost one volatile read, and allocate nothing, while no record of a flag a thread set itself is counted (#2139). threadSetDaemon records the decision only after setDaemon returned, so a call that throws (an already started thread) records nothing.")
public final class AgentThreadHooks {

    /** Explicit {@code setDaemon} decisions seen by a woven call site, by thread identity. */
    private static final WeakInstances<Boolean> EXPLICIT_DAEMON = new WeakInstances<>();

    /** Threads that inherited the daemon flag from one that is a daemon outside the test as well (#2277). */
    private static final WeakInstances<Boolean> DAEMON_BY_DESCENT = new WeakInstances<>();

    /**
     * Platform builders a woven call site gave a {@code daemon} decision, by builder identity;
     * copied to each thread the builder then makes, as the builder itself applies it to them.
     */
    private static final WeakInstances<Boolean> BUILDER_DAEMON = new WeakInstances<>();

    /**
     * Platform threads the agent saw constructed in a woven class, by identity, with the daemon
     * flag of the thread that constructed each, which is the flag it inherited.
     */
    private static final WeakInstances<Boolean> CONSTRUCTED_IN_WOVEN_CODE = new WeakInstances<>();

    /**
     * The {@code FutureTask} a woven {@code new Thread(task)} on this thread handed over, waiting
     * for the constructor to finish and {@link #threadConstructed} to pair it with the thread
     * (#1350).
     */
    private static final ThreadLocal<@Nullable Object> PENDING_TARGET = new ThreadLocal<>();

    /**
     * Each {@code FutureTask} a woven class constructed a thread around, and that thread (#1350).
     * Weak both ways: the thread holds its task, so a strong value would keep the key alive.
     */
    private static final WeakInstances<WeakReference<Thread>> TASK_RUNNERS = new WeakInstances<>();

    /** The other way round: each of those threads, and its task (#2299). */
    private static final WeakInstances<WeakReference<FutureTask<?>>> TASKS_RUN = new WeakInstances<>();

    /** Whether {@link #TASK_RUNNERS} was ever written, so a get looks nothing up until it was. */
    private static volatile boolean taskRunnersSeen;

    /**
     * Factories a woven {@code factory()} call took from a platform builder, by identity, with the
     * daemon decision a woven call site gave the builder by then, if any: the factory applies the
     * builder's settings as they were when it was made.
     */
    private static final WeakInstances<Optional<Boolean>> BUILDER_FACTORIES = new WeakInstances<>();

    /** Whether the agent installed the thread substitutions in this JVM. */
    private static volatile boolean threadWeavingInstalled;

    /** Whether the agent installed the lock substitutions without the rest, for {@code fields=true} or {@code arrays=true}. */
    private static volatile boolean lockWeavingInstalled;

    private AgentThreadHooks() {
    }

    /**
     * Called by the agent once the transformer carrying the thread substitutions is installed.
     *
     * <p>Not {@code TelemetryRegistry.start()}: the registry starts for every attach, including
     * one without {@code collections=true}, where {@code setDaemon} is not woven and the absence
     * of a recorded decision says nothing.
     */
    public static void threadWeavingInstalled() {
        threadWeavingInstalled = true;
    }

    /**
     * Called by the agent once a transformer that weaves lock calls but not the thread substitutions
     * is installed: {@code fields=true} or {@code arrays=true} without {@code collections=true} (#1869).
     *
     * @since 1.17.0
     */
    public static void lockWeavingInstalled() {
        lockWeavingInstalled = true;
    }

    /** {@return whether lock calls are woven but the waits that let a lock go, {@code Condition.await}, are not} */
    static boolean locksWovenWithoutWaits() {
        return lockWeavingInstalled && !threadWeavingInstalled;
    }

    /**
     * {@return whether woven {@code setDaemon} calls are being recorded in this JVM}
     *
     * <p>Until they are, a missing decision must be read as "not observed", never as "not made".
     */
    public static boolean isThreadWeavingInstalled() {
        return threadWeavingInstalled;
    }

    /**
     * {@return whether the agent is attached but weaves no lock calls in this JVM}
     *
     * <p>Lock calls, such as {@code ReentrantLock.lock()}, are woven with {@code collections=true},
     * {@code fields=true} or {@code arrays=true} (#1869), so this is the agent running without any of
     * them. A field access it records then never shows a lock of that kind as held, and a finding that
     * says "no lock" means only that none was seen (#1866).
     *
     * @since 1.15.1
     */
    public static boolean lockCallsUnseen() {
        return TelemetryRegistry.isRunning() && !threadWeavingInstalled && !lockWeavingInstalled;
    }

    /**
     * Weaves {@link Thread#start()}.
     *
     * <p>Besides the edge, the start tells the telemetry bridge that the child works for this
     * thread, so a child a worker starts is attributed to the worker's run (#745).
     *
     * <p>Only a thread the agent also saw constructed is an observed start for
     * {@link DaemonThreadHygieneDetector}: one constructed where nothing is woven may have been
     * given {@code setDaemon(true)} there, so it is recorded the way a hand recording is, and its
     * flag speaks for it (#737). So is one whose flag is no longer the one it inherited with no
     * woven decision seen, since something unwoven decided it (#856), and one that inherited the flag
     * from a thread that is a daemon outside the test too.
     *
     * @param receiver the thread to start
     */
    public static void threadStart(Thread receiver) {
        DaemonThreadHygieneDetector detector = AsyncTestContext.currentDaemonThreadHygieneDetector();
        if (detector != null) {
            if (observedUndecidedOrDecided(receiver) && DAEMON_BY_DESCENT.get(receiver) == null) {
                detector.recordObservedStart(receiver);
            } else {
                detector.recordThread(receiver, null);
            }
        }
        forkAndAttribute(receiver);
        receiver.start();
    }

    /**
     * {@return whether the agent saw {@code thread} constructed and either saw its daemon decision
     * or can tell none was made: its flag is still the one it inherited}
     */
    private static boolean observedUndecidedOrDecided(Thread thread) {
        Boolean inherited = CONSTRUCTED_IN_WOVEN_CODE.get(thread);
        return inherited != null
                && (EXPLICIT_DAEMON.get(thread) != null || thread.isDaemon() == inherited);
    }

    /**
     * Called right after a woven class constructs a platform thread (#737): after a
     * {@code new Thread(...)}, and after the superclass constructor call in the constructor of a
     * {@code Thread} subclass. An inserted call rather than a substitution, so there is no
     * original call to perform.
     *
     * @param thread the thread just constructed; never {@code null}, since the weaver hands over
     *               the reference the constructor initialised
     */
    public static void threadConstructed(Thread thread) {
        constructedHere(thread);
        Object task = PENDING_TARGET.get();
        if (task != null) {
            PENDING_TARGET.remove();
            willRun(task, thread);
        }
    }

    /**
     * Notes the flag {@code thread} inherited from the calling thread. A worker is a daemon because the
     * runner made it one, which nobody decided. A thread of the run that is no worker may be a daemon of
     * its own accord, by a woven decision or as a virtual thread and a fork-join worker always are; it is
     * one outside the test too, and so is what it constructs (#2277). One made in unwoven code may have
     * its flag from a worker, so it says nothing, also when a factory or a {@code Timer} did decide it: a
     * thread left by a task on such a daemon pool is reported.
     */
    private static void constructedHere(Thread thread) {
        Thread parent = Thread.currentThread();
        boolean daemon = parent.isDaemon();
        if (daemon && AsyncTestContext.notAWorker() && AsyncTestContext.currentDaemonThreadHygieneDetector() != null
                && (EXPLICIT_DAEMON.get(parent) != null || DAEMON_BY_DESCENT.get(parent) != null
                    || parent.isVirtual() || parent instanceof java.util.concurrent.ForkJoinWorkerThread)) {
            DAEMON_BY_DESCENT.put(thread, Boolean.TRUE);
        }
        CONSTRUCTED_IN_WOVEN_CODE.put(thread, daemon);
    }

    /** Notes that {@code thread} will run {@code task} when that is a {@code FutureTask} (#1350). */
    private static void willRun(@Nullable Object task, Thread thread) {
        if (task instanceof FutureTask<?> future) {
            TASK_RUNNERS.put(task, new WeakReference<>(thread));
            TASKS_RUN.put(thread, new WeakReference<>(future));
            taskRunnersSeen = true;
        }
    }

    /**
     * Called by a woven class just before the constructor of a {@code new Thread(task)} or
     * {@code new Thread(task, name)} runs, with or without a leading {@code ThreadGroup}, or of a
     * {@code new Thread(group, task, name, stackSize)}, or before a direct subclass's
     * {@code super(task, ...)} call to one of them, with {@code task} (#1350, #1401). A {@code FutureTask} run
     * this way is run by {@code Thread.run} inside the JDK, which nothing weaves, so this is the
     * only place the library can learn which thread will run it. The pairing completes in
     * {@link #threadConstructed}. Inserted, not substituted, so there is no call to perform; runs
     * inside user code, so it must not throw.
     *
     * @param target the {@code Runnable} the thread is being constructed around
     * @since 1.14.4
     */
    public static void threadTarget(Object target) {
        // Set or cleared on every call: a construction that threw never reached threadConstructed,
        // and its task must not be paired with the next thread built here (#1418).
        if (target instanceof FutureTask) {
            PENDING_TARGET.set(target);
        } else {
            PENDING_TARGET.remove();
        }
    }

    /** The {@code inheritThreadLocals} argument set aside by {@link #inheritThreadLocalsParked} (#1442). */
    private static final ThreadLocal<Boolean> PARKED_INHERIT = new ThreadLocal<>();

    /**
     * Sets aside the {@code inheritThreadLocals} argument of a
     * {@code new Thread(group, task, name, stackSize, inheritThreadLocals)}, so the woven code can
     * reach the task beneath it and hand it to {@link #threadTarget} (#1442). The agent inserts this
     * and {@link #inheritThreadLocalsUnparked} around that hand-over, on the constructing thread,
     * with nothing in between that constructs another thread. Inserted, not substituted; runs inside
     * user code, so it must not throw.
     *
     * @param inherit the argument the constructor is about to be called with
     * @since 1.15.0
     */
    public static void inheritThreadLocalsParked(boolean inherit) {
        PARKED_INHERIT.set(Boolean.valueOf(inherit));
    }

    /**
     * {@return the {@code inheritThreadLocals} argument {@link #inheritThreadLocalsParked} set
     * aside, for the constructor the woven code calls next (#1442)}; {@code true}, the JDK's
     * default, if none was set aside, which the woven code never lets happen
     *
     * @since 1.15.0
     */
    public static boolean inheritThreadLocalsUnparked() {
        Boolean parked = PARKED_INHERIT.get();
        PARKED_INHERIT.remove();
        return parked == null || parked;
    }

    /**
     * {@return the thread a woven class constructed around {@code task}, or {@code null}}
     *
     * <p>A get that observed the task complete waits for this thread to end and joins it, since
     * nothing runs on it after the task returns (#1350).
     */
    static @Nullable Thread runnerOf(Object task) {
        if (!taskRunnersSeen) {
            return null;
        }
        WeakReference<Thread> runner = TASK_RUNNERS.get(task);
        return runner == null ? null : runner.get();
    }

    /** {@return the {@code FutureTask} a woven class constructed {@code thread} around, or {@code null}} */
    static @Nullable FutureTask<?> taskOf(Thread thread) {
        if (!taskRunnersSeen) {
            return null;
        }
        WeakReference<FutureTask<?>> task = TASKS_RUN.get(thread);
        return task == null ? null : task.get();
    }

    /**
     * {@return whether the agent saw {@code thread} constructed in a woven class, which is what
     * makes a missing daemon decision on it evidence rather than a blind spot}
     *
     * @param thread the thread to check
     */
    public static boolean constructedInWovenCode(Thread thread) {
        return CONSTRUCTED_IN_WOVEN_CODE.get(thread) != null;
    }

    /**
     * {@return the daemon flag {@code thread} inherited from the thread that constructed it, when
     * the agent saw it constructed in a woven class, or {@code null}}
     *
     * <p>A flag that differs from this with no woven decision seen was decided where nothing is
     * woven (#856).
     *
     * @param thread the thread to check
     */
    public static @Nullable Boolean inheritedDaemon(Thread thread) {
        return CONSTRUCTED_IN_WOVEN_CODE.get(thread);
    }

    /**
     * Weaves {@link Thread.Builder.OfPlatform#daemon(boolean)} (#737). The JDK keeps the decision
     * on the builder and applies it inside {@code unstarted}, where nothing is woven, so it is
     * kept here as well and carried to the thread by {@link #threadBuilderUnstarted}.
     *
     * @param receiver the builder the call site invoked
     * @param on       whether the threads it makes from now on are daemon
     * @return what the builder returned, which is the builder itself
     */
    public static Thread.Builder.OfPlatform threadBuilderDaemon(Thread.Builder.OfPlatform receiver,
                                                                boolean on) {
        Thread.Builder.OfPlatform result = receiver.daemon(on);
        BUILDER_DAEMON.put(receiver, on);
        return result;
    }

    /**
     * Weaves {@link Thread.Builder.OfPlatform#daemon()}, which is {@code daemon(true)}.
     *
     * @param receiver the builder the call site invoked
     * @return what the builder returned, which is the builder itself
     */
    public static Thread.Builder.OfPlatform threadBuilderDaemon(Thread.Builder.OfPlatform receiver) {
        Thread.Builder.OfPlatform result = receiver.daemon();
        BUILDER_DAEMON.put(receiver, Boolean.TRUE);
        return result;
    }

    /**
     * Weaves {@link Thread.Builder#unstarted(Runnable)} (#737): the thread counts as constructed
     * in the woven class that called it, and takes as its own the daemon decision a woven call
     * site gave the builder, if any.
     *
     * @param receiver the builder the call site invoked
     * @param task     what the thread will run; the builder rejects {@code null}
     * @return the unstarted thread
     */
    public static Thread threadBuilderUnstarted(Thread.Builder receiver, Runnable task) {
        Thread thread = receiver.unstarted(task);
        willRun(task, thread);
        if (!thread.isVirtual()) {
            constructedWithDecision(thread, BUILDER_DAEMON.get(receiver));
        }
        return thread;
    }

    /**
     * Marks {@code thread} constructed in woven code, with the decision a woven call site gave the
     * builder behind it, if any.
     */
    private static void constructedWithDecision(Thread thread, @Nullable Boolean daemon) {
        if (daemon != null) {
            EXPLICIT_DAEMON.put(thread, daemon);
        }
        constructedHere(thread);
    }

    /**
     * Weaves {@link Thread.Builder#factory()} (#856). A platform builder's factory makes its
     * threads inside the JDK, where nothing is woven, so the factory is remembered here with the
     * builder's daemon decision as it stands, which is what the JDK copies into the factory.
     *
     * @param receiver the builder the call site invoked
     * @return the factory the builder returned
     */
    public static ThreadFactory threadBuilderFactory(Thread.Builder receiver) {
        ThreadFactory factory = receiver.factory();
        if (receiver instanceof Thread.Builder.OfPlatform) {
            BUILDER_FACTORIES.put(factory, Optional.ofNullable(BUILDER_DAEMON.get(receiver)));
        }
        return factory;
    }

    /**
     * Weaves {@link ThreadFactory#newThread(Runnable)} (#856): a thread from a factory a woven
     * {@code factory()} call took from a platform builder counts as constructed in the woven class
     * that called this, and takes the builder's daemon decision, as a builder's {@code unstarted}
     * does. Any other factory is only called. A {@code FutureTask} handed to the factory is
     * recorded as run by the thread it returned, as a {@code new Thread(task)} is, so a woven
     * {@code get} on it orders the task before the read (#1401).
     *
     * @param receiver the factory the call site invoked
     * @param task     what the thread will run
     * @return the thread the factory returned, which a factory may leave {@code null}
     */
    public static @Nullable Thread threadFactoryNewThread(ThreadFactory receiver, Runnable task) {
        Thread thread = receiver.newThread(task);
        if (thread != null) {
            willRun(task, thread); // the thread a get on the task can join once it is done (#1401)
        }
        if (thread != null && !thread.isVirtual()) {
            Optional<Boolean> decision = BUILDER_FACTORIES.get(receiver);
            if (decision != null) {
                constructedWithDecision(thread, decision.orElse(null));
            }
        }
        return thread;
    }

    /**
     * The start's edge and attribution, for a thread about to be started.
     *
     * <p>Only a thread that has not started yet: a second start throws, and a fork recorded for a
     * thread already running would be taken up by it as an edge that never existed.
     */
    private static void forkAndAttribute(Thread thread) {
        if (thread.getState() == Thread.State.NEW) {
            ThreadLeakDetector leaks = AsyncTestContext.currentThreadLeakDetector();
            if (leaks != null) {
                // Reported at analysis if still alive: the start is all the detector needs (#1056).
                leaks.recordThreadStart(thread, thread.getName());
            }
            ControlledSchedule.starting(thread); // a controlled round adopts the child (#1024)
            Perturbation.starting(thread); // and a perturbed one (#2073)
            HappensBefore.fork(thread);
            TelemetryRegistry.threadStarting(thread);
            AsyncTestContext.threadSpawned(thread);
        }
    }

    /**
     * Weaves {@link Thread.Builder#start(Runnable)} (#834), which the JDK implements as
     * {@code unstarted(task)} followed by {@code start()}: this does the same through the woven
     * forms of both, so the start carries the fork and the attribution, and the thread carries the
     * daemon decision a woven call site gave the builder (#737). {@code Thread.Builder} is sealed
     * to the JDK's two builders.
     *
     * @param receiver the builder the call site invoked
     * @param task     what the thread runs; the builder rejects {@code null}
     * @return the started thread
     */
    public static Thread threadBuilderStart(Thread.Builder receiver, Runnable task) {
        Thread thread = threadBuilderUnstarted(receiver, task);
        threadStart(thread);
        return thread;
    }

    /**
     * Weaves {@link Thread#startVirtualThread(Runnable)} (#834): an unnamed virtual thread from
     * the default builder, which is what the JDK method creates, forked and attributed like a
     * woven {@code Thread.start} and then started.
     *
     * @param task what the thread runs; {@code null} is rejected as by the JDK method
     * @return the started thread
     */
    public static Thread threadStartVirtual(Runnable task) {
        Thread thread = Thread.ofVirtual().unstarted(task);
        willRun(task, thread);
        forkAndAttribute(thread);
        thread.start();
        return thread;
    }

    /**
     * Weaves {@link Thread#isAlive()} (#834). A {@code false} answer about a thread that ran is an
     * acquire of everything it did, as a returned join is; a {@code true} one orders nothing, and
     * {@link HappensBefore#join} ignores a thread that never started.
     *
     * @param receiver the thread asked about
     * @return whether it is alive
     */
    public static boolean threadIsAlive(Thread receiver) {
        ControlledSchedule.point(); // a loop that polls this has to let the thread run
        boolean alive = receiver.isAlive();
        if (!alive) {
            HappensBefore.join(receiver);
        }
        return alive;
    }

    /**
     * Weaves {@link Thread#getState()}: {@code TERMINATED} says what a {@code false} from
     * {@link #threadIsAlive} does, and any other state orders nothing.
     *
     * @param receiver the thread asked about
     * @return its state
     * @since 1.17.0
     */
    public static Thread.State threadGetState(Thread receiver) {
        ControlledSchedule.point(); // as in threadIsAlive
        Thread.State state = receiver.getState();
        if (state == Thread.State.TERMINATED) {
            HappensBefore.join(receiver);
        }
        return state;
    }

    /**
     * Weaves {@link Thread#interrupt()}: whoever finds the thread interrupted comes after what the calling one did before
     * this call, the interrupted thread itself or another (JLS 17.4.4). {@code InterruptHandlerWeaver} puts
     * {@link #interruptSetOnThread} or {@link #interruptSetOnThisThread} in front of it, which are not about order.
     *
     * @param receiver the thread to interrupt
     * @since 1.17.0
     */
    public static void threadInterrupt(Thread receiver) {
        ControlledSchedule.point();
        Interrupts.comingTo(receiver);
        receiver.interrupt();
    }

    /**
     * Weaves {@link Thread#isInterrupted()}: a {@code true} answer orders the caller after whoever interrupted the thread,
     * a {@code false} one orders nothing.
     *
     * @param receiver the thread asked about
     * @return whether it was interrupted
     * @since 1.17.0
     */
    public static boolean threadIsInterrupted(Thread receiver) {
        ControlledSchedule.point(); // a loop that polls this has to let the other thread run
        boolean interrupted = receiver.isInterrupted();
        if (interrupted) {
            Interrupts.foundOn(receiver);
        }
        return interrupted;
    }

    /**
     * Weaves {@link ThreadGroup#interrupt()}, as {@link #threadInterrupt} for each thread the group has, in its
     * subgroups too (#2301).
     *
     * @param receiver the group whose threads to interrupt
     * @since 1.17.0
     */
    public static void threadGroupInterrupt(ThreadGroup receiver) {
        ControlledSchedule.point();
        Thread[] live = new Thread[receiver.activeCount() + 1];
        int found = receiver.enumerate(live);
        while (found == live.length) { // it leaves out without a word what has no room
            live = new Thread[found * 2];
            found = receiver.enumerate(live);
        }
        for (int i = 0; i < found; i++) {
            Interrupts.comingTo(live[i]);
        }
        receiver.interrupt();
    }

    /** A join is about to block the calling thread, which three detectors judge by where it happens. */
    private static void joining(Thread receiver) {
        AlienCallUnderLockDetector.wovenBlocking("Thread.join");
        if (BlockingPlaces.watched() && receiver.isAlive()) {
            BlockingPlaces.blocking("Thread.join");
        }
    }

    /**
     * Weaves {@link Thread#join()}.
     *
     * @param receiver the thread to join
     * @throws InterruptedException if interrupted while waiting
     */
    public static void threadJoin(Thread receiver) throws InterruptedException {
        joining(receiver);
        // A point that, for a child of a controlled round, waits inside the schedule (#1024).
        ControlledSchedule.joining(receiver);
        receiver.join();
        HappensBefore.join(receiver);
    }

    /**
     * Weaves {@link Thread#join(long)}, which may return with the thread still running; the
     * model then ignores the join.
     *
     * @param receiver the thread to join
     * @param millis   how long to wait
     * @throws InterruptedException if interrupted while waiting
     */
    public static void threadJoin(Thread receiver, long millis) throws InterruptedException {
        joining(receiver);
        receiver.join(millis);
        HappensBefore.join(receiver);
    }

    /**
     * Weaves {@link Thread#join(long, int)}.
     *
     * @param receiver the thread to join
     * @param millis   how long to wait
     * @param nanos    additional nanoseconds to wait
     * @throws InterruptedException if interrupted while waiting
     */
    public static void threadJoin(Thread receiver, long millis, int nanos)
            throws InterruptedException {
        joining(receiver);
        receiver.join(millis, nanos);
        HappensBefore.join(receiver);
    }

    /**
     * Weaves {@link Thread#join(Duration)}.
     *
     * @param receiver the thread to join
     * @param duration how long to wait
     * @return whether the thread terminated
     * @throws InterruptedException if interrupted while waiting
     */
    public static boolean threadJoin(Thread receiver, Duration duration)
            throws InterruptedException {
        joining(receiver);
        boolean terminated = receiver.join(duration);
        if (terminated) {
            HappensBefore.join(receiver);
        }
        return terminated;
    }

    /**
     * Weaves {@link Thread#setDaemon(boolean)}.
     *
     * @param receiver the thread
     * @param daemon   whether the thread should be daemon
     */
    public static void threadSetDaemon(Thread receiver, boolean daemon) {
        receiver.setDaemon(daemon);
        EXPLICIT_DAEMON.put(receiver, daemon);
    }

    /**
     * Weaves {@link Thread#setContextClassLoader(ClassLoader)}: where a task changes the class loader of the thread it
     * runs on is what the report names when the task leaves it so (#2326), and one set on another thread that is running is
     * what it names when a later task there begins with it (#2346).
     *
     * @param receiver the thread
     * @param loader   its new context class loader
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // this very thread
    public static void threadSetContextClassLoader(Thread receiver, @Nullable ClassLoader loader) {
        boolean own = receiver == Thread.currentThread(); // NOPMD CompareObjectsWithEquals - identity
        if (!own && receiver.isAlive()) {
            ThreadContextClassLoaderLeakDetector detector = AsyncTestContext.currentThreadContextClassLoaderLeakDetector();
            if (detector != null) {
                detector.loaderSetOn(receiver, loader); // before the call: the task it falls into may end right after it
            }
        }
        receiver.setContextClassLoader(loader);
        if (own) {
            ThreadContextClassLoaderLeakDetector.loaderSet();
        }
    }

    /**
     * Weaves {@code ClassLoader.loadClass(String)} (#2329).
     *
     * @param receiver the loader
     * @param name     the class to load
     * @return the class
     * @throws ClassNotFoundException when the loader does not find it
     * @since 1.17.0
     */
    public static Class<?> loadClass(ClassLoader receiver, String name) throws ClassNotFoundException {
        NonParallelCapableClassLoaderDetector detector = AsyncTestContext.currentNonParallelCapableClassLoaderDetector();
        if (detector == null) {
            return receiver.loadClass(name);
        }
        detector.enterLoad(receiver);
        try {
            return receiver.loadClass(name);
        } finally {
            detector.exitLoad();
        }
    }

    /**
     * Weaves {@code Class.forName(String, boolean, ClassLoader)}, for which the JVM asks the loader (#2329).
     *
     * @param name       the class to load
     * @param initialize whether to initialize it
     * @param loader     the loader; {@code null} for the bootstrap one
     * @return the class
     * @throws ClassNotFoundException when the loader does not find it
     * @since 1.17.0
     */
    public static Class<?> classForName(String name, boolean initialize, @Nullable ClassLoader loader)
            throws ClassNotFoundException {
        NonParallelCapableClassLoaderDetector detector = AsyncTestContext.currentNonParallelCapableClassLoaderDetector();
        if (detector == null || loader == null) {
            return Class.forName(name, initialize, loader);
        }
        detector.enterLoad(loader);
        try {
            return Class.forName(name, initialize, loader);
        } finally {
            detector.exitLoad();
        }
    }

    /**
     * Weaves {@code Runtime.addShutdownHook(Thread)} (#2330).
     *
     * @param receiver the runtime
     * @param hook     what the JVM is to start when it ends
     * @since 1.17.0
     */
    public static void addShutdownHook(Runtime receiver, @Nullable Thread hook) {
        ShutdownHookMisuseDetector detector = AsyncTestContext.currentShutdownHookMisuseDetector();
        if (detector == null || hook == null || hook.isAlive()) {
            receiver.addShutdownHook(hook); // one that runs already is refused
            return;
        }
        detector.recordRegistered(hook);
        boolean registered = false;
        try {
            receiver.addShutdownHook(hook);
            registered = true;
        } catch (IllegalArgumentException e) {
            registered = true; // it is registered already, and still is
            throw e;
        } finally {
            if (!registered) {
                detector.recordRemoved(hook);
            }
        }
    }

    /**
     * Weaves {@code Runtime.removeShutdownHook(Thread)} (#2330).
     *
     * @param receiver the runtime
     * @param hook     one that was registered
     * @return whether it was
     * @since 1.17.0
     */
    public static boolean removeShutdownHook(Runtime receiver, @Nullable Thread hook) {
        boolean removed = receiver.removeShutdownHook(hook);
        ShutdownHookMisuseDetector detector = removed ? AsyncTestContext.currentShutdownHookMisuseDetector() : null;
        if (detector != null) {
            detector.recordRemoved(hook);
        }
        return removed;
    }

    /**
     * {@return the flag a woven {@code setDaemon} call last set on {@code thread}, or
     * {@code null} if none was observed}
     *
     * @param thread the thread to check
     */
    public static @Nullable Boolean explicitDaemonSetting(Thread thread) {
        return EXPLICIT_DAEMON.get(thread);
    }

    /**
     * Inserted by the agent at the start of a method holding a {@code catch (InterruptedException
     * e)} that neither rethrows nor restores the interrupt flag: the method ran on a thread working
     * for a run, so the run exercised code that loses an interrupt if one arrives.
     *
     * <p>The handler's shape was judged from the bytecode when the class was woven; a test seldom
     * delivers the interrupt that would run it. Each detector keeps the locations it has seen, so
     * after the first entry of a run this costs one set lookup of the constant the weaver passed.
     *
     * @param locations the swallowing handlers, {@code Owner.method:line} joined by commas
     * @since 1.13.2
     */
    public static void interruptSwallowingMethodEntered(String locations) {
        // A run's worker has a slot; a thread a library started for itself has none (#1612).
        boolean onAWorker = se.deversity.asynctest.diagnostics.WorkerSlot.current()
                != se.deversity.asynctest.diagnostics.WorkerSlot.NONE;
        InterruptSwallowingDetector swallowing = AsyncTestContext.currentInterruptSwallowingDetector();
        if (swallowing != null) {
            swallowing.recordSwallowingHandlers(locations, Thread.currentThread(), onAWorker);
        }
        InterruptMonitor mishandling = AsyncTestContext.currentInterruptMonitor();
        if (mishandling != null) {
            mishandling.recordSwallowingHandlers(locations, onAWorker);
        }
    }

    /**
     * Per method with a retrying handler, keyed by its handlers' locations, how often this thread
     * entered it, so a restore can tell a second one in the same call from one in the next (#2009).
     * Per method, so a call of another woven method between two restores starts nothing. A recursive
     * call of the same method does: the outer call's later restores count with the inner call's.
     */
    private static final ThreadLocal<Map<String, long[]>> RETRYING_CALLS = ThreadLocal.withInitial(HashMap::new);

    /** Per retrying handler, the call of its method it last restored in on this thread and how often there. */
    private static final ThreadLocal<Map<String, long[]>> RESTORED = ThreadLocal.withInitial(HashMap::new);

    /**
     * Inserted by {@code InterruptHandlerWeaver} at the start of a method holding an
     * {@code InterruptedException} handler that restores the flag and goes round its loop, back
     * into the call it caught from (#2009). Replaces nothing, must not throw, and costs one set
     * lookup once a run has seen the locations.
     *
     * @param locations the handlers, {@code Owner.method:line} joined by commas
     * @since 1.15.2
     */
    public static void interruptRetryingMethodEntered(String locations) {
        InterruptMonitor mishandling = AsyncTestContext.currentInterruptMonitor();
        if (mishandling != null) {
            RETRYING_CALLS.get().computeIfAbsent(locations, k -> new long[1])[0]++;
            mishandling.recordRetryingHandlers(locations);
        }
    }

    /**
     * Inserted by {@code InterruptHandlerWeaver} right after each
     * {@code Thread.currentThread().interrupt()}, or {@code interrupt()} on a local slot only ever
     * stored from {@code Thread.currentThread()} (#2118), on a path of a handler
     * {@link #interruptRetryingMethodEntered} names, so it runs once per restore. A second restore by
     * one handler in one call of the method means the call it went back into threw at once
     * (#2009). Replaces nothing and must not throw.
     *
     * @param methodLocations the method's retrying handlers, as its start named them
     * @param location        the restoring handler, {@code Owner.method:line}
     * @since 1.15.2
     */
    public static void interruptRetryingFlagRestored(String methodLocations, String location) {
        InterruptMonitor mishandling = AsyncTestContext.currentInterruptMonitor();
        if (mishandling == null) {
            return;
        }
        long[] calls = RETRYING_CALLS.get().get(methodLocations);
        if (calls == null) {
            return; // the method started before a run was in place
        }
        long call = calls[0];
        long[] seen = RESTORED.get().computeIfAbsent(location, k -> new long[2]);
        if (seen[0] != call) {
            seen[0] = call;
            seen[1] = 0;
        }
        seen[1]++;
        if (seen[1] == 2) {
            mishandling.recordRetriedHandler(location, Thread.currentThread());
        }
    }
    /**
     * Where this thread's interrupt flag came from (#1964), kept while it says something: a flag
     * this thread set, or an interrupt taken and not yet put back. Each origin names the run it
     * was recorded in, held weakly, so a flag set before a run, or in another, is never this run's,
     * and a pool thread does not keep a finished run's detectors alive. The record is updated
     * whether or not a run is in place, so a flag consumed between runs is gone in the next.
     */
    private static final class InterruptOrigin {
        /** Where this thread set the flag that is still set, or null when it is clear or came from elsewhere. */
        @Nullable String pending;
        @Nullable WeakReference<InterruptMonitor> pendingRun;
        /** An interrupt was taken, by a catch or a {@code Thread.interrupted()} that returned true, and not put back. */
        boolean owed;
        /** Where the taken interrupt was set by this thread, or null when it came from elsewhere. */
        @Nullable String owedFrom;
        @Nullable WeakReference<InterruptMonitor> owedRun;
        /** The exception the last catch took, so the same one caught again keeps its origin. */
        @Nullable WeakReference<Throwable> lastCaught;
        /**
         * The frame that called the method which took the interrupt, and its height from the
         * bottom of the stack: a restore puts the taken interrupt back only while that frame is
         * still there, so one taken and dropped long ago does not make a fresh flag look restored.
         */
        @Nullable String takerCaller;
        int takerCallerHeight = -1;

        /** Takes the flag: what was pending becomes owed, until a restore puts it back. */
        void take() {
            owed = true;
            owedFrom = pending;
            owedRun = pendingRun;
            setPending(null, null);
        }

        /**
         * Sets where this thread's own flag came from, keeping {@link #PENDING_SELF_SETS} the count
         * of records holding one, so {@link #interruptCallProtected} can tell when none does (#2139).
         */
        void setPending(@Nullable String where, @Nullable WeakReference<InterruptMonitor> run) {
            if ((pending == null) != (where == null)) {
                PENDING_SELF_SETS.addAndGet(where == null ? -1 : 1);
            }
            pending = where;
            pendingRun = run;
        }
    }

    private static final StackWalker FRAMES = StackWalker.getInstance();

    /**
     * {@return the frame's class and method, which with its height names one invocation closely
     * enough} Not the descriptor: from JDK 25 a walker without {@code RETAIN_CLASS_REFERENCE}
     * refuses it.
     */
    private static String frameId(StackWalker.StackFrame frame) {
        return frame.getClassName() + '.' + frame.getMethodName();
    }

    /** {@return the calling thread's frames, top first, or none when the walk fails: a hook must not throw} */
    private static List<StackWalker.StackFrame> frames() {
        try {
            return FRAMES.walk(java.util.stream.Stream::toList);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /**
     * Where the woven method that called a hook sits in {@link #frames()}, called from a helper the
     * hook called: frames, the helper, the hook, the woven method. {@link #interruptSetOnThread}
     * adds one frame above that, and {@link #interruptThroughAMethodReference} and
     * {@link #interruptThroughAnUnboundReference} two, their own and the lambda's, with the woven
     * method perhaps not on the stack at all (#2118, #2146); the check reads the frame's height from
     * the bottom, so it holds.
     */
    private static final int WOVEN = 3;

    /**
     * Records the frame that called the woven method taking an interrupt. Called directly from a
     * hook. Walks the stack, which only a taken interrupt pays for.
     */
    private static void markTaker(InterruptOrigin origin) {
        List<StackWalker.StackFrame> frames = frames();
        if (frames.size() <= WOVEN + 1) {
            origin.takerCaller = null;
            origin.takerCallerHeight = -1;
            return;
        }
        origin.takerCaller = frameId(frames.get(WOVEN + 1));
        origin.takerCallerHeight = frames.size() - 1 - (WOVEN + 1);
    }

    /**
     * {@return whether the frame {@link #markTaker} recorded is still on the stack at its height}
     * Called directly from a hook. The woven method calling the hook may be that frame itself,
     * back from the method that took the interrupt.
     */
    private static boolean takerStillOnTheStack(InterruptOrigin origin) {
        String caller = origin.takerCaller;
        if (caller == null) {
            return false;
        }
        List<StackWalker.StackFrame> frames = frames();
        int index = frames.size() - 1 - origin.takerCallerHeight;
        return index >= WOVEN && index < frames.size() && frameId(frames.get(index)).equals(caller);
    }

    private static final ThreadLocal<InterruptOrigin> INTERRUPT_ORIGIN = new ThreadLocal<>();

    /** {@return this thread's record, a new one when it had none} */
    private static InterruptOrigin interruptOrigin() {
        InterruptOrigin origin = INTERRUPT_ORIGIN.get();
        if (origin == null) {
            origin = new InterruptOrigin();
            INTERRUPT_ORIGIN.set(origin);
        }
        return origin;
    }

    /**
     * Drops this thread's record whatever it says, at the end of an invocation (#2139 review). A
     * record names the run it was made in, so none is of use to the next one, and a record kept
     * past its run on a worker that ends would hold the probe's gate open for the rest of the JVM.
     * Called from {@code AsyncTestContext.uninstall()}.
     */
    static void interruptOriginDropped() {
        InterruptOrigin origin = INTERRUPT_ORIGIN.get();
        if (origin != null) {
            origin.setPending(null, null);
            INTERRUPT_ORIGIN.remove();
        }
    }

    /** Drops this thread's record once it says nothing, so an idle thread keeps no library object. */
    private static void forgetIfIdle(InterruptOrigin origin) {
        if (origin.pending == null && !origin.owed) {
            INTERRUPT_ORIGIN.remove();
        }
    }

    /**
     * Inserted by {@code InterruptHandlerWeaver} right before each
     * {@code Thread.currentThread().interrupt()} (#1964). A flag already set is left as it is, with
     * its origin, so a second restore of an interrupt from outside is still from outside. After an
     * interrupt was taken, and while the frame that called the method taking it is still on the
     * stack, this puts it back, with the taken one's origin; otherwise this thread sets the flag
     * here. Walks the stack only when an interrupt is owed. Replaces nothing and must not throw.
     *
     * @param location the call, {@code Owner.method:line}
     * @since 1.15.2
     */
    public static void interruptSetOnThisThread(String location) {
        if (Thread.currentThread().isInterrupted()) {
            return;
        }
        InterruptMonitor monitor = AsyncTestContext.currentInterruptMonitor();
        InterruptOrigin origin = INTERRUPT_ORIGIN.get();
        if (origin == null && monitor == null) {
            return; // nothing owed, and outside a run a fresh flag is no run's
        }
        if (origin == null) {
            origin = interruptOrigin();
        }
        if (origin.owed && takerStillOnTheStack(origin)) {
            origin.owed = false;
            origin.setPending(origin.owedFrom, origin.owedRun);
        } else {
            origin.owed = false;
            origin.setPending(monitor == null ? null : location, monitor == null ? null : new WeakReference<>(monitor));
        }
        forgetIfIdle(origin);
    }

    /**
     * Inserted by {@code InterruptHandlerWeaver} right before every {@code Thread.interrupt()} that
     * is not {@code Thread.currentThread().interrupt()}, with its receiver (#2098). When the
     * receiver is the calling thread, as {@code self.interrupt()} on a {@code Thread} stored earlier
     * is, this is that thread setting its own flag, and {@link #interruptSetOnThisThread} takes it;
     * an interrupt of any other thread costs one comparison. A self-interrupt that would be ignored
     * (outside a run with nothing owed, or with the flag already set) allocates nothing after the
     * thread's first call (#2152), and one made inside the
     * calling thread's own {@code interrupt()} override is the override's caller's (#2150).
     * Replaces nothing and must not throw.
     *
     * @param target   the thread about to be interrupted; {@code null} makes the call throw, not this
     * @param location the call, {@code Owner.method:line}
     * @since 1.15.2
     */
    @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // the calling thread itself
    public static void interruptSetOnThread(@Nullable Thread target, String location) {
        if (target == Thread.currentThread() && aSetWouldCount() && !insideAnInterruptOverride()) {
            // Marked, since a call through a reference is often a shutdown() of the loop's own.
            interruptSetOnThisThread(location + InterruptMonitor.THROUGH_A_REFERENCE);
        }
    }

    /**
     * {@return whether {@link #interruptSetOnThisThread} would record a set this thread made now}
     * Its early returns, taken first, so a self-interrupt it would ignore (outside a run with
     * nothing owed, or with the flag already set) neither walks the stack nor builds the marked
     * location (#2152).
     */
    private static boolean aSetWouldCount() {
        return !Thread.currentThread().isInterrupted()
                && (AsyncTestContext.currentInterruptMonitor() != null || INTERRUPT_ORIGIN.get() != null);
    }

    /** Kept classes let a frame be told to be the calling thread's own override; made on first use (#2150 review). */
    private static volatile @Nullable StackWalker classFrames;

    /**
     * Whether a class, or one of its superclasses below {@code Thread}, may declare {@code interrupt()};
     * held apart, so it is made only when a thread interrupting itself is first checked. A JDK class
     * (one the bootstrap loader defined, {@code VirtualThread} for one) counts as not declaring it: no
     * woven code runs under its override. A class whose methods cannot be listed, one naming a class
     * that is absent, counts as declaring it, so the walk decides.
     */
    private static final class OverridesInterrupt {
        static final ClassValue<Boolean> CACHE = new ClassValue<>() {
            @Override
            protected Boolean computeValue(Class<?> type) {
                try {
                    for (Class<?> c = type; c != null && c != Thread.class && c.getClassLoader() != null;
                            c = c.getSuperclass()) {
                        for (java.lang.reflect.Method method : c.getDeclaredMethods()) {
                            // A no-argument interrupt() declared here can only be the override.
                            if ("interrupt".equals(method.getName()) && method.getParameterCount() == 0) {
                                return true;
                            }
                        }
                    }
                    return false;
                } catch (RuntimeException | LinkageError e) {
                    // A signature naming a class that is absent: the walk decides, as it did before.
                    return true;
                }
            }
        };
    }

    /**
     * {@return whether the calling thread's own {@code interrupt()} override, one its class or a
     * superclass of it declares, is on its stack} A {@code super.interrupt()} it reaches, directly
     * or through a helper or a lambda, is the interrupt the call into the override stands for,
     * followed at that call when it was woven; taken again here, it would see the flag still clear
     * and record a restore that dispatched to the override as the thread's own set (#2146 review,
     * #2150). Only an override of the calling thread's class counts: a worker that interrupts itself
     * inside another thread's override, a supervisor interrupting its workers, made that set itself.
     * Any override frame of a class the calling thread is an instance of still counts, so two
     * threads of one overriding class, or of a class and its subclass, interrupting each other
     * inside the override are taken for one. An interface's default {@code interrupt()} does not count
     * either, though the thread may implement it. A thread whose class declares no override is answered
     * without a walk; a walk that fails, a security manager refusing the walker for one, answers no.
     */
    private static boolean insideAnInterruptOverride() {
        try {
            Thread self = Thread.currentThread();
            if (!OverridesInterrupt.CACHE.get(self.getClass())) {
                return false;
            }
            StackWalker walker = classFrames;
            if (walker == null) {
                walker = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
                classFrames = walker;
            }
            return walker.walk(frames -> frames.anyMatch(frame -> "interrupt".equals(frame.getMethodName())
                    && "()V".equals(frame.getDescriptor())
                    && frame.getDeclaringClass() != Thread.class
                    && Thread.class.isAssignableFrom(frame.getDeclaringClass()) // not an interface's default
                    && frame.getDeclaringClass().isInstance(self)));
        } catch (RuntimeException | LinkageError e) {
            return false;
        }
    }

    /**
     * Inserted by {@code InterruptHandlerWeaver} as the target of a method reference bound to one
     * thread, {@code self::interrupt}, in place of {@code Thread.interrupt()} (#2118). Runs when the
     * reference runs, on whatever thread runs it: a thread that interrupts itself this way sets the
     * flag as its own, as through a stored reference, and the interrupt then goes ahead as the
     * reference would have sent it.
     *
     * @param target   the thread the reference was bound to
     * @param location where the reference was made, {@code method:line}
     * @since 1.15.3
     */
    public static void interruptThroughAMethodReference(Thread target, String location) {
        interruptSetOnThread(target, location);
        Interrupts.comingTo(target);
        target.interrupt();
    }

    /**
     * Inserted by {@code InterruptHandlerWeaver} as the target of an unbound
     * {@code Thread::interrupt}, in place of {@code Thread.interrupt()} (#2146), as
     * {@link #interruptThroughAMethodReference} for a bound one: the thread comes when the reference
     * is applied, the location was captured where it was made. Capturing it makes the reference a
     * capturing lambda: each evaluation of the site allocates one, where the JDK's non-capturing
     * {@code Thread::interrupt} is one cached instance.
     *
     * @param location where the reference was made, {@code method:line}
     * @param target   the thread the reference is applied to; {@code null} throws as the call would
     * @since 1.15.3
     */
    public static void interruptThroughAnUnboundReference(String location, Thread target) {
        interruptSetOnThread(target, location);
        Interrupts.comingTo(target);
        target.interrupt();
    }

    /**
     * Inserted by {@code InterruptHandlerWeaver} as the target of a {@code Thread::interrupted} method reference, in
     * place of {@code Thread.interrupted()} (#2301): the flag of whatever thread runs the reference, followed as
     * {@link #interruptFlagCleared} follows a call.
     *
     * @return what {@code Thread.interrupted()} returned
     * @since 1.17.0
     */
    public static boolean interruptedThroughAMethodReference() {
        boolean wasSet = Thread.interrupted();
        interruptFlagCleared(wasSet);
        return wasSet;
    }

    /**
     * How many threads hold a record of a flag they set themselves (#2139), so
     * {@link #interruptCallProtected} costs one volatile read while none does, and stops reading a
     * thread-local once every such record was taken, dropped by a probe or dropped at the end of an
     * invocation. A record the count never hears the end of keeps it up for the rest of the JVM: one
     * made outside a run on a thread that then ends, or one the JDK erases with a common-pool
     * worker's thread-locals between tasks (JDK 25 and later). That costs the thread-local read the
     * gate saves, never a wrong answer, since a count too high only makes the probe look.
     */
    private static final java.util.concurrent.atomic.AtomicInteger PENDING_SELF_SETS =
            new java.util.concurrent.atomic.AtomicInteger();

    /** {@return how many threads hold a record of a flag they set themselves, for tests (#2139)} */
    static int pendingSelfSets() {
        return PENDING_SELF_SETS.get();
    }

    /**
     * Inserted by {@code InterruptHandlerWeaver} right before each call inside a range that a catch
     * of {@code InterruptedException} leaving its loop protects (#2117). A flag this thread set and
     * that code the agent does not weave cleared since, a library's {@code Thread.interrupted()} or
     * a catch that swallows, is no longer the flag: the record of where it came from is dropped, so
     * a stop from outside that sets it again is not taken for the thread's own. Replaces nothing,
     * takes nothing and must not throw; while no record of a flag a thread set itself is counted it
     * costs one volatile read and allocates nothing, and otherwise a thread-local read (#2139).
     *
     * @since 1.15.3
     */
    public static void interruptCallProtected() {
        if (PENDING_SELF_SETS.get() <= 0) {
            return;
        }
        InterruptOrigin origin = INTERRUPT_ORIGIN.get();
        if (origin != null && origin.pending != null && !Thread.currentThread().isInterrupted()) {
            origin.setPending(null, null);
            forgetIfIdle(origin);
        }
    }

    /**
     * Inserted by {@code InterruptHandlerWeaver} right after each {@code Thread.interrupted()},
     * with what it returned (#1964). A flag it cleared was taken, as a catch takes one, so a
     * {@code was = Thread.interrupted()} restored later keeps where it came from, and the thread comes
     * after whoever set it. Replaces nothing
     * and must not throw; when the flag was clear it returns at once, so a loop polling it pays
     * one branch.
     *
     * @param wasSet what {@code Thread.interrupted()} returned
     * @since 1.15.2
     */
    public static void interruptFlagCleared(boolean wasSet) {
        if (!wasSet) {
            return;
        }
        Interrupts.foundOn(Thread.currentThread());
        InterruptOrigin origin = interruptOrigin();
        origin.take();
        origin.lastCaught = null;
        markTaker(origin);
    }

    /**
     * Inserted by {@code InterruptHandlerWeaver} at the start of each catch of
     * {@code InterruptedException}, {@code Exception} or {@code Throwable}, with what it caught
     * (#1964). An interrupt it took clears the flag; the same exception caught again, as a
     * try-with-resources rethrows it, keeps the origin it had. When the catch leaves the loop
     * around the call it caught from, and the flag it took was set by this thread itself in this
     * run, the loop stopped on its own code's interrupt rather than on a stop from outside, and the
     * run's {@link InterruptMonitor} is told. The thread comes after whoever interrupted it. Replaces
     * nothing and must not throw.
     *
     * @param caught   what the catch caught; anything but an {@code InterruptedException} is ignored
     * @param loopExit the catch, {@code Owner.method:line}, when it leaves a loop; null otherwise
     * @since 1.15.2
     */
    @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // the same exception, and the same run
    public static void interruptCaught(Throwable caught, @Nullable String loopExit) {
        if (!(caught instanceof InterruptedException)) {
            return;
        }
        Interrupts.foundOn(Thread.currentThread());
        InterruptOrigin origin = interruptOrigin();
        WeakReference<Throwable> last = origin.lastCaught;
        if (last == null || last.get() != caught) {
            origin.take();
            origin.lastCaught = new WeakReference<>(caught);
            markTaker(origin);
        }
        String setAt = origin.owedFrom;
        WeakReference<InterruptMonitor> setIn = origin.owedRun;
        if (loopExit == null || setAt == null || setIn == null) {
            return;
        }
        InterruptMonitor monitor = AsyncTestContext.currentInterruptMonitor();
        if (monitor != null && setIn.get() == monitor) {
            monitor.recordLoopStoppedByOwnInterrupt(loopExit, setAt, Thread.currentThread());
        }
    }
}
