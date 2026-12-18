package se.deversity.asynctest;

import kotlin.coroutines.CoroutineContext;
import kotlin.coroutines.jvm.internal.BaseContinuationImpl;
import kotlinx.coroutines.BlockingCoroutine;
import kotlinx.coroutines.Job;
import kotlinx.coroutines.internal.ScopeCoroutine;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.telemetry.ClassInitHooks;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A coroutine step on a thread no run owns, one of kotlinx's shared {@code Dispatchers.Default} or
 * {@code IO} workers, is lent the run its coroutine was launched or stepped in (#2202). The Kotlin
 * consumer fixture shows it end to end; these pin each way a run is found, with stand-ins that carry
 * kotlinx's class names, since the library's tests have no Kotlin.
 */
class CoroutineRunLendingTest {

    /** A launched coroutine's job, with the job it is a child of. */
    private static final class LaunchedJob implements Job {
        private final @Nullable Job parent;

        LaunchedJob(@Nullable Job parent) {
            this.parent = parent;
        }

        @Override
        public @Nullable Job getParent() {
            return parent;
        }
    }

    /** A step of the coroutine {@code job} names, noting the run its thread works for while it runs. */
    private static final class Step extends BaseContinuationImpl {
        private final CoroutineContext context;
        @Nullable AsyncTestContext during;

        Step(CoroutineContext context) {
            this.context = context;
        }

        @Override
        public CoroutineContext getContext() {
            return context;
        }

        @Override
        protected Object invokeSuspend(Object result) {
            during = AsyncTestContext.agentContext();
            return result;
        }
    }

    private static AsyncTestContext newRun() {
        return new AsyncTestContext(AsyncTestConfig.builder()
                .detectAll(false).detectKotlinFlowAndChannelConcurrency(true).build());
    }

    /** Steps {@code context}'s coroutine on a fresh thread that works for {@code run}. */
    private static void stepOnARunThread(AsyncTestContext run, CoroutineContext context) throws Exception {
        onAFreshThread(() -> {
            AsyncTestContext.install(run);
            try {
                AgentCoroutineHooks.coroutineStep(new Step(context), "resumed");
            } finally {
                AsyncTestContext.uninstall();
            }
        });
    }

    /** {@return the run a step of {@code context}'s coroutine was lent on a fresh thread no run owns} */
    private static @Nullable AsyncTestContext lentOnAWorker(CoroutineContext context) throws Exception {
        Step step = new Step(context);
        AtomicReference<@Nullable AsyncTestContext> after = new AtomicReference<>();
        onAFreshThread(() -> {
            AgentCoroutineHooks.coroutineStep(step, "resumed");
            after.set(AsyncTestContext.agentContext());
        });
        assertNull(after.get(), "a loan lasts for the step only");
        return step.during;
    }

    private interface Body {
        void run() throws Throwable;
    }

    private static void onAFreshThread(Body body) throws Exception {
        AtomicReference<@Nullable Throwable> failed = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                body.run();
            } catch (Throwable t) { // NOPMD AvoidCatchingThrowable - handed to the test thread
                failed.set(t);
            }
        }, "coroutine-lending-test");
        thread.start();
        thread.join(10_000);
        assertFalse(thread.isAlive(), "the step did not finish");
        Throwable thrown = failed.get();
        if (thrown != null) {
            throw new AssertionError(thrown);
        }
    }

    @Test
    void aStepOnAWorkerIsLentTheRunItsCoroutineSteppedIn() throws Exception {
        AsyncTestContext run = newRun();
        Job job = new LaunchedJob(null);
        stepOnARunThread(run, job);

        assertSame(run, lentOnAWorker(job), "the run the coroutine stepped in");
    }

    @Test
    void aThreadsRememberedRunIsDroppedOnceItIsAnalysed() throws Exception {
        AsyncTestContext first = newRun();
        AsyncTestContext second = newRun();
        Job job = new LaunchedJob(null);
        Step afterFirst = new Step(job);
        Step afterSecond = new Step(job);
        ExecutorService thread = Executors.newSingleThreadExecutor();
        try {
            // The thread remembers the coroutine for the first run, and is lent it from its cache.
            onThread(thread, () -> {
                stepUnder(first, job);
                AgentCoroutineHooks.coroutineStep(afterFirst, "resumed");
            });
            assertSame(first, afterFirst.during, "lent from the thread's own cache");

            // Once the first run is analysed, the same thread stepping it for the second run takes it
            // over, and a step there with no run is lent the second.
            first.analyzeAllNamed();
            onThread(thread, () -> {
                stepUnder(second, job);
                AgentCoroutineHooks.coroutineStep(afterSecond, "resumed");
            });
            assertSame(second, afterSecond.during, "the analysed run in the cache was replaced");
        } finally {
            thread.shutdownNow();
        }
    }

    @Test
    void aWorkersCachedRunIsReplacedOnceItIsAnalysed() throws Exception {
        AsyncTestContext first = newRun();
        AsyncTestContext second = newRun();
        Job job = new LaunchedJob(null);
        Step beforeAnalysis = new Step(job);
        Step afterAnalysis = new Step(job);
        stepOnARunThread(first, job);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            onThread(worker, () -> AgentCoroutineHooks.coroutineStep(beforeAnalysis, "resumed"));
            first.analyzeAllNamed();
            stepOnARunThread(second, job);
            onThread(worker, () -> AgentCoroutineHooks.coroutineStep(afterAnalysis, "resumed"));
        } finally {
            worker.shutdownNow();
        }

        assertSame(first, beforeAnalysis.during, "the worker remembered the first run");
        assertSame(second, afterAnalysis.during, "and looked again once it was analysed");
    }

    /** Runs {@code body} on {@code thread}, a thread kept across steps so its cache is kept too. */
    private static void onThread(ExecutorService thread, Body body) throws Exception {
        thread.submit(() -> {
            try {
                body.run();
            } catch (Throwable t) { // NOPMD AvoidCatchingThrowable - handed to the test thread
                throw new AssertionError(t);
            }
            return null;
        }).get(10, TimeUnit.SECONDS);
    }

    private static void stepUnder(AsyncTestContext run, Job job) throws Throwable {
        AsyncTestContext.install(run);
        try {
            AgentCoroutineHooks.coroutineStep(new Step(job), "resumed");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    void aChildFirstSteppedOnAWorkerIsLentItsLaunchersRun() throws Exception {
        AsyncTestContext run = newRun();
        Job launched = new LaunchedJob(null);
        onAFreshThread(() -> {
            AsyncTestContext.install(run);
            try {
                AgentCoroutineHooks.coroutineLaunched(launched, "CoroutineRunLendingTest:launch");
            } finally {
                AsyncTestContext.uninstall();
            }
        });

        assertSame(run, lentOnAWorker(new LaunchedJob(new LaunchedJob(launched))),
                "a grandchild's first step beats any launch hook of its own: found through its ancestors");
    }

    @Test
    void aStartingCoroutineIsRememberedForTheRunThatStartsIt() throws Exception {
        AsyncTestContext run = newRun();
        Job produced = new LaunchedJob(null);
        Job unowned = new LaunchedJob(null);
        onAFreshThread(() -> {
            AsyncTestContext.install(run);
            try {
                AgentCoroutineHooks.coroutineStarting(produced);
                AgentCoroutineHooks.coroutineStarting(null);
            } finally {
                AsyncTestContext.uninstall();
            }
        });
        onAFreshThread(() -> AgentCoroutineHooks.coroutineStarting(unowned));

        assertSame(run, lentOnAWorker(produced), "its first step, on a worker, is lent the run (#2205)");
        assertNull(lentOnAWorker(unowned), "started on a thread of no run");
    }

    @Test
    void aCoroutineAClassInitializerStartsBelongsToNoRun() throws Exception {
        AsyncTestContext run = newRun();
        Job started = new LaunchedJob(null);
        Job launched = new LaunchedJob(null);
        onAFreshThread(() -> {
            AsyncTestContext.install(run);
            ClassInitHooks.entered();
            try {
                AgentCoroutineHooks.coroutineStarting(started);
                AgentCoroutineHooks.coroutineLaunched(launched, "Singleton.<clinit>");
            } finally {
                ClassInitHooks.exited();
                AsyncTestContext.uninstall();
            }
        });
        stepOnARunThread(newRun(), new LaunchedJob(null)); // so the hook is past its first-coroutine check

        assertNull(lentOnAWorker(started), "a singleton's coroutine outlives the run that first touched its class");
        assertNull(lentOnAWorker(launched), "and so does one its launch hook reports");
    }

    /** A job the leak detector can ask, still running. */
    public static final class RunningJob implements Job {
        private final @Nullable Job parent;

        RunningJob() {
            this(null);
        }

        RunningJob(@Nullable Job parent) {
            this.parent = parent;
        }

        @Override
        public @Nullable Job getParent() {
            return parent;
        }

        /** {@return always {@code true}} */
        public boolean isActive() {
            return true;
        }
    }

    @Test
    void aClassInitializersLaunchIsNoLeakOfTheRun() throws Exception {
        AsyncTestContext run = new AsyncTestContext(AsyncTestConfig.builder()
                .detectAll(false).detectUnstructuredCoroutineLeak(true).build());
        Job singleton = new RunningJob();
        Job leaked = new RunningJob();
        onAFreshThread(() -> {
            AsyncTestContext.install(run);
            try {
                ClassInitHooks.entered();
                AgentCoroutineHooks.coroutineLaunched(singleton, "Singleton.<clinit>");
                ClassInitHooks.exited();
                AgentCoroutineHooks.coroutineLaunched(leaked, "Body.launch");
            } finally {
                AsyncTestContext.uninstall();
            }
        });

        String report = run.unstructuredCoroutineLeakDetector.analyze().toString();
        assertTrue(report.contains("Body.launch"), "the body's own launch leaked: " + report);
        assertFalse(report.contains("<clinit>"), "the singleton's runs as long as its class: " + report);
    }

    /** Launches from a static initializer the agent did not weave, as with {@code collections=true} alone. */
    private static final class UnwovenSingleton {
        static final Job CONSUMER = new RunningJob();

        static {
            AgentCoroutineHooks.coroutineLaunched(CONSUMER, "UnwovenSingleton.start");
        }
    }

    @Test
    void aLaunchInAnUnwovenInitializerIsNoLeakEither() throws Exception {
        AsyncTestContext run = new AsyncTestContext(AsyncTestConfig.builder()
                .detectAll(false).detectUnstructuredCoroutineLeak(true).build());
        AtomicReference<Job> touched = new AtomicReference<>();
        onAFreshThread(() -> {
            AsyncTestContext.install(run);
            try {
                touched.set(UnwovenSingleton.CONSUMER);
                AgentCoroutineHooks.coroutineLaunched(new RunningJob(), "Body.launch");
            } finally {
                AsyncTestContext.uninstall();
            }
        });

        assertTrue(touched.get() instanceof RunningJob, "the initializer ran on the run's thread");
        String report = run.unstructuredCoroutineLeakDetector.analyze().toString();
        assertTrue(report.contains("Body.launch"), "the body's own launch leaked: " + report);
        assertFalse(report.contains("UnwovenSingleton"), "the singleton's runs as long as its class: " + report);
    }

    /** Its own class, so this test is the one that runs the initializer. */
    private static final class UnwovenRelay {
        static final Job CONSUMER = new RunningJob();

        static {
            AgentCoroutineHooks.coroutineLaunched(CONSUMER, "UnwovenRelay.start");
        }
    }

    /** No step is woven with {@code collections=true} alone, so only the job's parents name the launcher (#2214). */
    @Test
    void whatAnUnwovenInitializersCoroutineLaunchesLaterIsNoLeak() throws Exception {
        AsyncTestContext run = new AsyncTestContext(AsyncTestConfig.builder()
                .detectAll(false).detectUnstructuredCoroutineLeak(true).build());
        AtomicReference<Job> touched = new AtomicReference<>();
        onAFreshThread(() -> {
            AsyncTestContext.install(run);
            try {
                touched.set(UnwovenRelay.CONSUMER);
                Job child = new RunningJob(UnwovenRelay.CONSUMER);
                AgentCoroutineHooks.coroutineLaunched(child, "UnwovenRelay.child");
                AgentCoroutineHooks.coroutineLaunched(new RunningJob(new LaunchedJob(child)), "UnwovenRelay.grandchild");
                Job own = new RunningJob();
                AgentCoroutineHooks.coroutineLaunched(own, "Body.launch");
                AgentCoroutineHooks.coroutineLaunched(new RunningJob(own), "Body.child");
            } finally {
                AsyncTestContext.uninstall();
            }
        });

        assertTrue(touched.get() instanceof RunningJob, "the initializer ran on the run's thread");
        String report = run.unstructuredCoroutineLeakDetector.analyze().toString();
        assertTrue(report.contains("Body.launch") && report.contains("Body.child"),
                "the body's own coroutine and its child leaked: " + report);
        assertFalse(report.contains("UnwovenRelay"),
                "a child lives no longer than the singleton's coroutine it belongs to: " + report);
    }

    @Test
    void anAnalysedOwnerDoesNotHideALiveAncestor() throws Exception {
        AsyncTestContext first = newRun();
        AsyncTestContext second = newRun();
        Job parent = new LaunchedJob(null);
        Job child = new LaunchedJob(parent);
        onAFreshThread(() -> {
            AsyncTestContext.install(first);
            try {
                AgentCoroutineHooks.coroutineStarting(child);
            } finally {
                AsyncTestContext.uninstall();
            }
        });
        first.analyzeAllNamed();
        stepOnARunThread(second, parent);

        assertSame(second, lentOnAWorker(child), "its own run is over, its parent's is not");
    }

    @Test
    void aWithContextBlockIsRememberedAsItsCaller() throws Exception {
        AsyncTestContext run = newRun();
        Job caller = new LaunchedJob(null);
        stepOnARunThread(run, new ScopeCoroutine(caller));

        assertSame(run, lentOnAWorker(caller), "the scope's step remembered the coroutine that waits for it");
    }

    @Test
    void aRunBlockingBodyOnAWorkerIsLentTheRunThatBlocks() throws Exception {
        AsyncTestContext run = newRun();
        AtomicReference<@Nullable BlockingCoroutine> blocking = new AtomicReference<>();
        onAFreshThread(() -> {
            AsyncTestContext.install(run);
            try {
                AgentCoroutineHooks.blockingIn(run);
                blocking.set(new BlockingCoroutine(Thread.currentThread()));
            } finally {
                AsyncTestContext.uninstall();
            }
        });
        BlockingCoroutine body = blocking.get();

        assertSame(run, lentOnAWorker(body), "found through the thread runBlocking blocks");
        assertSame(run, lentOnAWorker(new LaunchedJob(body)), "and so is a child of its body");
    }

    @Test
    void anAnalysedRunIsNotLent() throws Exception {
        AsyncTestContext run = newRun();
        Job job = new LaunchedJob(null);
        stepOnARunThread(run, job);
        run.analyzeAllNamed();

        assertNull(lentOnAWorker(job), "a run whose analysis started takes nothing more");
    }

    @Test
    void theRunThatSteppedACoroutineFirstKeepsIt() throws Exception {
        AsyncTestContext first = newRun();
        AsyncTestContext second = newRun();
        Job job = new LaunchedJob(null);
        stepOnARunThread(first, job);
        stepOnARunThread(second, job);

        assertSame(first, lentOnAWorker(job), "a thread another run owns does not take the coroutine over");

        first.analyzeAllNamed();
        stepOnARunThread(second, job);
        assertSame(second, lentOnAWorker(job), "once the first run is analysed, the next one to step it owns it");
    }

    @Test
    void aStepWithNoJobOrAnUnknownCoroutineIsNotLent() throws Exception {
        stepOnARunThread(newRun(), new LaunchedJob(null)); // so the hook is past its first-coroutine check

        assertNull(lentOnAWorker(key -> null), "a continuation without a Job");
        assertNull(lentOnAWorker(new LaunchedJob(null)), "a coroutine no run launched or stepped");
    }

    @Test
    void anAncestorBeyondTheWalksReachIsNotFound() throws Exception {
        AsyncTestContext run = newRun();
        Job top = new LaunchedJob(null);
        stepOnARunThread(run, top);
        Job job = top;
        for (int depth = 0; depth < 70; depth++) {
            job = new LaunchedJob(job);
        }

        assertNull(lentOnAWorker(job), "64 parents at most are walked");
        assertSame(run, lentOnAWorker(new LaunchedJob(new LaunchedJob(top))), "a near one is");
    }
}
