package se.deversity.asynctest;

import kotlin.coroutines.CoroutineContext;
import kotlin.coroutines.jvm.internal.BaseContinuationImpl;
import kotlinx.coroutines.BlockingCoroutine;
import kotlinx.coroutines.Job;
import kotlinx.coroutines.internal.ScopeCoroutine;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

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
    void theSameThreadStepsTheCoroutineOnceItsRunIsGone() throws Throwable {
        AsyncTestContext run = newRun();
        Job job = new LaunchedJob(null);
        Step onRun = new Step(job);
        Step after = new Step(job);
        onAFreshThread(() -> {
            AsyncTestContext.install(run);
            try {
                AgentCoroutineHooks.coroutineStep(onRun, "resumed");
            } finally {
                AsyncTestContext.uninstall();
            }
            AgentCoroutineHooks.coroutineStep(after, "resumed");
        });

        assertSame(run, onRun.during, "on the run's own thread, its own run");
        assertSame(run, after.during, "the thread's remembered coroutine, lent without the shared map");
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
