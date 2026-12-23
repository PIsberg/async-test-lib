package se.deversity.asynctest;

import kotlin.coroutines.Continuation;
import kotlin.coroutines.CoroutineContext;
import kotlin.coroutines.intrinsics.CoroutineSingletons;
import kotlin.coroutines.jvm.internal.BaseContinuationImpl;
import kotlinx.coroutines.Job;
import kotlinx.coroutines.channels.ReceiveChannel;
import kotlinx.coroutines.channels.SendChannel;
import kotlinx.coroutines.flow.FlowCollector;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.telemetry.ClassInitHooks;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The agent feed of {@code KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY} (#2194), driven through the hooks
 * the agent weaves in place of {@code emit}, {@code send}, {@code receive} and {@code cancel}. A
 * call that returns {@code COROUTINE_SUSPENDED} stays open until the next step of the continuation
 * it was made with: two coroutines inside one collector's emit is reported, and so is a sender still
 * suspended on a channel nobody closed; a resumed or cancelled one is not. kotlinx is not on the
 * test class path, so the collector and channels are stand-ins with its names, and with no Job to
 * read each emitter is its thread, which is why the overlapping emit comes from a second thread.
 */
class AgentChannelHooksTest {

    private static final Object SUSPENDED = CoroutineSingletons.COROUTINE_SUSPENDED;

    @BeforeEach
    void install() {
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder()
                .detectAll(false).detectKotlinFlowAndChannelConcurrency(true).build()));
    }

    @AfterEach
    void uninstall() {
        AsyncTestContext.uninstall();
    }

    private static String report() {
        return AsyncTestContext.kotlinFlowAndChannelConcurrencyDetector().analyze().toString();
    }

    /** A coroutine whose step makes one woven call, which returns what the stand-in answers. */
    private static final class Coroutine extends BaseContinuationImpl {
        private final BiFunction<Object, Continuation, Object> call;
        private boolean resumed;

        private final CoroutineContext context;

        Coroutine(BiFunction<Object, Continuation, Object> call) {
            this(key -> null, call);
        }

        /** A step of the coroutine {@code context} names. */
        Coroutine(CoroutineContext context, BiFunction<Object, Continuation, Object> call) {
            this.context = context;
            this.call = call;
        }

        @Override
        public CoroutineContext getContext() {
            return context;
        }

        @Override
        protected Object invokeSuspend(Object result) {
            if (resumed) {
                return result;
            }
            resumed = true;
            return call.apply(result, this);
        }

        /** Runs the step as the woven resumeWith would, on this thread. */
        Object step(Object result) throws Throwable {
            return AgentCoroutineHooks.coroutineStep(this, result);
        }
    }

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

    /** A collector whose emit suspends, as one that does real work between suspensions does. */
    public static final class SuspendingCollector implements FlowCollector {
        @Override
        public Object emit(Object value, Continuation continuation) {
            return SUSPENDED;
        }
    }

    /** A rendezvous channel nobody receives from: every send suspends. */
    public static final class Rendezvous implements SendChannel, ReceiveChannel {
        volatile boolean cancelled;

        @Override
        public Object send(Object element, Continuation continuation) {
            return SUSPENDED;
        }

        @Override
        public boolean close(Throwable cause) {
            return true;
        }

        @Override
        public Object receive(Continuation continuation) {
            return SUSPENDED;
        }

        @Override
        public void cancel(CancellationException cause) {
            cancelled = true;
        }
    }

    private static Object emitInStep(FlowCollector collector) throws Throwable {
        Coroutine coroutine = new Coroutine((r, c) -> uncheckedEmit(collector, c));
        coroutine.step(null);
        return coroutine;
    }

    private static Object uncheckedEmit(FlowCollector collector, Continuation continuation) {
        try {
            return AgentCoroutineHooks.flowEmit(collector, "value", continuation);
        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable - the stand-ins never throw
            throw new IllegalStateException(t);
        }
    }

    private static Object uncheckedSend(SendChannel channel, Continuation continuation) {
        try {
            return AgentCoroutineHooks.channelSend(channel, "element", continuation);
        } catch (Throwable t) { // NOPMD AvoidCatchingThrowable - the stand-ins never throw
            throw new IllegalStateException(t);
        }
    }

    /** Runs {@code body} on a thread of its own working for this test's run, as a second worker would. */
    private static void onAnotherThread(ThrowingRunnable body) throws Exception {
        AsyncTestContext run = AsyncTestContext.currentContext();
        CompletableFuture<Void> done = new CompletableFuture<>();
        Thread thread = new Thread(() -> {
            AsyncTestContext.install(run);
            try {
                body.run();
                done.complete(null);
            } catch (Throwable t) { // NOPMD AvoidCatchingThrowable - handed to the test thread
                done.completeExceptionally(t);
            } finally {
                AsyncTestContext.uninstall();
            }
        });
        thread.start();
        done.get(10, TimeUnit.SECONDS);
        thread.join(10_000);
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Throwable;
    }

    @Test
    @DisplayName("a second emitter entering while the first is suspended inside emit is reported")
    void anEmitThatSuspendedIsStillInside() throws Throwable {
        SuspendingCollector collector = new SuspendingCollector();
        Coroutine first = new Coroutine((r, c) -> uncheckedEmit(collector, c));
        onAnotherThread(() -> first.step(null));

        emitInStep(collector);

        assertTrue(report().contains("Concurrent emit on FlowCollector"),
                "the first emitter had not returned from emit: " + report());
    }

    @Test
    @DisplayName("an emit whose coroutine was resumed has returned, so the next one is alone")
    void aResumedEmitHasReturned() throws Throwable {
        SuspendingCollector collector = new SuspendingCollector();
        Coroutine first = new Coroutine((r, c) -> uncheckedEmit(collector, c));
        onAnotherThread(() -> {
            first.step(null);
            first.step("resumed");
        });

        emitInStep(collector);

        assertFalse(report().contains("Concurrent emit"), "the first emit returned when it was resumed: " + report());
    }

    @Test
    @DisplayName("a sender suspended on a channel nobody closed is reported, and a cancelled one is not")
    void aSenderLeftWaiting() throws Throwable {
        Rendezvous abandoned = new Rendezvous();
        new Coroutine((r, c) -> uncheckedSend(abandoned, c)).step(null);
        Rendezvous cancelled = new Rendezvous();
        new Coroutine((r, c) -> uncheckedSend(cancelled, c)).step(null);
        AgentCoroutineHooks.channelCancelDefault(cancelled, null, 1, null);

        assertTrue(cancelled.cancelled, "the bridge was called through");
        String report = report();
        assertTrue(report.contains("Stuck channel waiter") && report.contains("1 coroutine(s) still in send"),
                "the abandoned sender is still suspended: " + report);
        assertEquals(1, report.split("Stuck channel waiter", -1).length - 1,
                "the cancelled channel's sender is not a finding: " + report);
    }

    @Test
    @DisplayName("a coroutine a static initializer started is no run's, on the run's own threads too (#2205 review)")
    void aClassInitializersCoroutineIsNotTheRuns() throws Throwable {
        Job singleton = new LaunchedJob(null);
        Job child = new LaunchedJob(singleton);
        ClassInitHooks.entered();
        try {
            AgentCoroutineHooks.coroutineStarting(singleton);
            // Unconfined: its first step runs here, inside the initializer.
            new Coroutine(singleton, (r, c) -> uncheckedSend(new Rendezvous(), c)).step(null);
        } finally {
            ClassInitHooks.exited();
        }
        // Resumed on a thread of the run, as on a worker the run made the dispatcher start.
        new Coroutine(singleton, (r, c) -> {
            AgentCoroutineHooks.coroutineStarting(child);
            return uncheckedSend(new Rendezvous(), c);
        }).step(null);
        new Coroutine(child, (r, c) -> uncheckedSend(new Rendezvous(), c)).step(null);
        assertFalse(report().contains("Stuck channel waiter"), "it waits for as long as its class lives: " + report());

        new Coroutine(new LaunchedJob(null), (r, c) -> uncheckedSend(new Rendezvous(), c)).step(null);
        assertTrue(report().contains("1 coroutine(s) still in send"), "a coroutine of the body's is still judged: " + report());
    }

    @Test
    @DisplayName("a class's coroutine steps before its launch hook runs, where kotlinx's start is not woven (#2205 review)")
    void aClassInitializersFirstStepBeatsItsMark() throws Throwable {
        Job singleton = new LaunchedJob(null);
        ClassInitHooks.entered();
        try {
            // Unconfined or UNDISPATCHED: launch runs the first step before it returns to the hook.
            new Coroutine(singleton, (r, c) -> uncheckedSend(new Rendezvous(), c)).step(null);
            AgentCoroutineHooks.coroutineLaunched(singleton, "Singleton.<clinit>");
        } finally {
            ClassInitHooks.exited();
        }
        new Coroutine(singleton, (r, c) -> uncheckedSend(new Rendezvous(), c)).step(null);

        assertFalse(report().contains("Stuck channel waiter"), "it waits for as long as its class lives: " + report());
    }

    @Test
    @DisplayName("a sender resumed by its receiver has left send")
    void aResumedSenderHasLeft() throws Throwable {
        Rendezvous channel = new Rendezvous();
        Coroutine sender = new Coroutine((r, c) -> uncheckedSend(channel, c));
        sender.step(null);
        sender.step("received");

        assertFalse(report().contains("Stuck channel waiter"), "the step that resumed it ended the wait: " + report());
    }

    @Test
    @DisplayName("a call made outside a coroutine step is not followed into its suspension")
    void outsideAStepNothingIsFollowed() throws Throwable {
        Rendezvous channel = new Rendezvous();
        Coroutine notStepped = new Coroutine((r, c) -> null);

        assertEquals(SUSPENDED, AgentCoroutineHooks.channelSend(channel, "element", notStepped));
        assertEquals(SUSPENDED, AgentCoroutineHooks.channelReceive(channel, notStepped));

        assertFalse(report().contains("Stuck channel waiter"),
                "no step would ever end the wait, so it ended when the call returned: " + report());
    }

    @Test
    @DisplayName("with no run, every call is made unchanged")
    void withoutARunTheCallIsUnchanged() throws Throwable {
        AsyncTestContext.uninstall();
        try {
            Rendezvous channel = new Rendezvous();
            Coroutine coroutine = new Coroutine((r, c) -> null);
            assertEquals(SUSPENDED, AgentCoroutineHooks.flowEmit(new SuspendingCollector(), "v", coroutine));
            assertEquals(SUSPENDED, AgentCoroutineHooks.channelSend(channel, "e", coroutine));
            assertTrue(AgentCoroutineHooks.channelClose(channel, null));
            assertTrue(AgentCoroutineHooks.channelCloseDefault(channel, null, 1, null));
            AgentCoroutineHooks.channelCancel(channel, null);
            assertTrue(channel.cancelled);
        } finally {
            install();
        }
    }
}
