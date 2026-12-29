package se.deversity.asynctest.diagnostics;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AgentConcurrencyUtilHooks;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

/**
 * A drain that gave up its turn with work still counted (#1950), fed exactly as the woven
 * {@code AtomicInteger} and {@code Executor.execute} hooks feed it.
 *
 * <p>The shape is the work-in-progress drain: a producer adds to a counter and schedules the drain
 * only when its add found the counter at 0, and the drain takes what it handled off the counter.
 * Every other add trusts the drain to come back for its work. The HiveMQ client's outgoing
 * handler stopped at a full send window, returned with work counted, and its acknowledgement path
 * rescheduled it only while resends remained, so every later publish waited forever.
 */
class MissedSignalDrainTest {

    /** An add that finds the counter at 0 takes the drain over, a hold the test's own thread never gives back. */
    @AfterEach
    void forgetWhatThisThreadTookOver() {
        HeldLocks.clear();
    }

    /** An executor that queues nothing: what the tests judge is the counter, not the task. */
    static final class Loop implements Executor {
        @Override
        public void execute(Runnable command) {
            // the tests run the drain themselves, on a thread of their own
        }
    }

    /** The drain the tests schedule; its name is what a finding names. */
    static final class Drain implements Runnable {
        private final AtomicInteger counter;
        private final int take;
        private final CountDownLatch hold;
        /** Counted down once the take was handed to the hook, not only made. */
        final CountDownLatch took = new CountDownLatch(1);

        Drain(AtomicInteger counter, int take, CountDownLatch hold) {
            this.counter = counter;
            this.take = take;
            this.hold = hold;
        }

        @Override
        public void run() {
            add(counter, -take, null);
            took.countDown();
            try {
                hold.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static final Executor LOOP = new Loop();
    /**
     * Every counter a test added to. The gates hold counters weakly, as they must; a test's last
     * use of a counter can come before its analysis, and a collection then would drop the gate.
     * The object owning a real counter keeps it reachable the same way.
     */
    private static final Set<Object> KEPT = ConcurrentHashMap.newKeySet();

    /**
     * A run that judges a stall at once, with a pass deferral limit long enough that no assertion of
     * silence depends on how quickly this machine runs; the default limit is pinned on its own.
     */
    private static MissedSignalDetector run() {
        return new MissedSignalDetector(Duration.ZERO, Duration.ofMinutes(10));
    }

    /** An add as a woven {@code getAndAdd} hands it over; the run watches a gated counter it adds to. */
    static void add(AtomicInteger counter, int delta, MissedSignalDetector run) {
        KEPT.add(counter);
        int previous = counter.getAndAdd(delta);
        if (MissedSignalDetector.agentCounterAdded(counter, previous, delta) && run != null) {
            run.agentWatch(counter);
        }
    }

    /** A schedule as the woven {@code Executor.execute} hands it over. */
    static void schedule(Runnable task, MissedSignalDetector run) {
        Object gated = MissedSignalDetector.agentTaskScheduled(LOOP, task);
        if (gated != null && run != null) {
            run.agentWatch(gated);
        }
    }

    /** Runs {@code body} on a thread of its own and waits for it to end. */
    static void onAnotherThread(Runnable body) throws InterruptedException {
        Thread thread = new Thread(body, "drainer");
        thread.start();
        thread.join(10_000);
        assertFalse(thread.isAlive(), "the drainer did not finish");
    }

    /** The producer half: the first add finds 0 and schedules the drain, the others only count. */
    static Drain produce(AtomicInteger counter, int adds, int take, MissedSignalDetector run) {
        Drain drain = new Drain(counter, take, new CountDownLatch(0));
        add(counter, 1, run);
        schedule(drain, run);
        for (int i = 1; i < adds; i++) {
            add(counter, 1, run);
        }
        return drain;
    }

    static List<String> findings(MissedSignalDetector run) {
        return run.analyze().abandonedDrains;
    }

    @Test
    void aDrainThatReturnsWithWorkCountedIsReported() throws InterruptedException {
        MissedSignalDetector run = run();
        AtomicInteger counter = new AtomicInteger();
        Drain drain = produce(counter, 3, 2, run);
        onAnotherThread(drain);          // takes 2 of 3 and returns: 1 still counted
        add(counter, 1, run);            // finds 1, so it schedules nothing

        List<String> found = findings(run);
        assertEquals(1, found.size(), found::toString);
        String finding = found.get(0);
        assertTrue(finding.contains("Drain") && finding.contains("Loop"), finding);
        assertTrue(finding.contains(" holds 2,") && finding.contains("the last take from it left 1,")
                && finding.contains("the 1 adds since the last take"), finding);
        assertTrue(run.analyze().hasIssues());
        assertTrue(run.analyze().toString().contains("work-in-progress"), run.analyze().toString());
    }

    /**
     * Through the woven {@code schedule} hook (#2105): an immediate schedule gates the drain as
     * {@code execute} does, and a delayed one gates nothing, since a drain waiting out its delay is
     * on no stack and would read as a lost one.
     */
    @Test
    void anImmediateScheduleGatesTheDrainAndADelayedOneDoesNot() throws InterruptedException {
        ScheduledThreadPoolExecutor queuesNothing = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
                return null; // the test runs the drain itself, as with Loop
            }
        };
        try {
            assertEquals(1, stalledAfterSchedule(queuesNothing, 0).size());
            assertEquals(List.of(), stalledAfterSchedule(queuesNothing, TimeUnit.HOURS.toMillis(1)));
        } finally {
            queuesNothing.shutdownNow();
        }
    }

    /** A scheduler that queues nothing, whatever the form: the tests run what they schedule themselves. */
    static ScheduledThreadPoolExecutor queuesNothing() {
        return new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
                return null;
            }

            @Override
            public <V> ScheduledFuture<V> schedule(java.util.concurrent.Callable<V> callable, long delay, TimeUnit unit) {
                return null;
            }

            @Override
            public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit) {
                return null;
            }

            @Override
            public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay, TimeUnit unit) {
                return null;
            }

            @Override
            public <T> java.util.concurrent.Future<T> submit(java.util.concurrent.Callable<T> task) {
                return null;
            }
        };
    }

    /**
     * A delayed schedule, and every other schedule that gates no drain, answers the add before it
     * (#2105): an {@code execute} that follows on the same thread, with no add between, is not taken
     * as gated by that add.
     */
    @Test
    void aScheduleThatGatesNothingLeavesNoAddForALaterExecute() {
        ScheduledThreadPoolExecutor queuesNothing = queuesNothing();
        try {
            run();
            java.util.Map<String, Runnable> forms = new java.util.LinkedHashMap<>();
            forms.put("a delayed schedule", () -> AgentConcurrencyUtilHooks.schedule(queuesNothing,
                    () -> { }, 1, TimeUnit.HOURS));
            forms.put("a Callable schedule", () -> AgentConcurrencyUtilHooks.schedule(queuesNothing,
                    () -> null, 0, TimeUnit.HOURS));
            forms.put("a fixed-rate schedule", () -> AgentConcurrencyUtilHooks.scheduleAtFixedRate(queuesNothing,
                    () -> { }, 1, 1, TimeUnit.HOURS));
            forms.put("a fixed-delay schedule", () -> AgentConcurrencyUtilHooks.scheduleWithFixedDelay(queuesNothing,
                    () -> { }, 1, 1, TimeUnit.HOURS));
            forms.put("a Callable submit", () -> AgentConcurrencyUtilHooks.submit(queuesNothing, () -> null));
            java.util.concurrent.CompletionService<Object> service =
                    new java.util.concurrent.ExecutorCompletionService<>(queuesNothing);
            forms.put("a completion service's submit", () -> AgentConcurrencyUtilHooks.completionSubmit(service, () -> null));
            forms.put("its Runnable submit",
                    () -> AgentConcurrencyUtilHooks.completionSubmit(service, () -> { }, null));
            forms.put("a runAsync on an executor", () -> AgentConcurrencyUtilHooks.runAsync(() -> { }, LOOP));
            forms.put("a runAsync", () -> AgentConcurrencyUtilHooks.runAsync(() -> { }));
            forms.put("a supplyAsync on an executor", () -> AgentConcurrencyUtilHooks.supplyAsync(() -> null, LOOP));
            forms.put("a supplyAsync", () -> AgentConcurrencyUtilHooks.supplyAsync(() -> null));
            forms.put("a delayed schedule with no unit", () -> AgentConcurrencyUtilHooks.schedule(queuesNothing,
                    () -> { }, 1, null));
            forms.forEach((form, call) -> {
                AtomicInteger counter = new AtomicInteger();
                add(counter, 1, null);
                call.run();
                assertEquals(null, MissedSignalDetector.agentTaskScheduled(LOOP,
                        new Drain(counter, 1, new CountDownLatch(0))), form + " left the add for a later execute");
            });
        } finally {
            queuesNothing.shutdownNow();
        }
    }

    /**
     * Every woven stage {@code *Async} method and every {@code invokeAll}/{@code invokeAny} hook gates
     * no drain (#2105 review), found by reflection so a hook added or left unwrapped fails here. Each
     * form sets the add before it aside during the call (a task its executor runs inline cannot take
     * it), answers it once the call returned, and puts it back when the call is rejected (a null
     * executor, a shut-down pool, or, for a form that takes no executor, a receiver whose own call
     * throws), for a fallback execute.
     */
    @Test
    void everyStageAndInvokeFormSetsTheAddAsideAndAnswersIt() throws Exception {
        run();
        ScheduledThreadPoolExecutor shutDown = new ScheduledThreadPoolExecutor(1);
        shutDown.shutdownNow();
        int forms = 0;
        int throwingReceivers = 0;
        for (java.lang.reflect.Method hook : AgentConcurrencyUtilHooks.class.getMethods()) {
            String name = hook.getName();
            boolean invoke = name.equals("invokeAll") || name.equals("invokeAny");
            if (!java.lang.reflect.Modifier.isStatic(hook.getModifiers()) || !(invoke || name.endsWith("Async"))) {
                continue;
            }
            forms++;
            String form = name + java.util.Arrays.toString(hook.getParameterTypes());
            AtomicInteger counter = new AtomicInteger();
            AtomicReference<Object> gatedInline = new AtomicReference<>();
            Executor inline = task -> {
                Object gated = MissedSignalDetector.agentTaskScheduled(LOOP, new Drain(counter, 1, new CountDownLatch(0)));
                if (gated != null) {
                    gatedInline.set(gated);
                    MissedSignalDetector.agentScheduleRefused(gated);
                }
                task.run();
            };
            add(counter, 1, null);
            callHook(hook, inline, false);
            assertNull(gatedInline.get(), form + ": a task run inline took the add before the call");
            assertGated(null, counter, form + " left the add for a later execute");
            // The add set aside during the call was answered, not just moved: a put-back restores nothing.
            MissedSignalDetector.agentScheduleThrew();
            assertGated(null, counter, form + " left the set-aside add unanswered");

            boolean refusable = invoke || java.util.Arrays.asList(hook.getParameterTypes()).contains(Executor.class);
            if (refusable) {
                AtomicInteger fresh = new AtomicInteger();
                add(fresh, 1, null);
                Executor refusing = invoke ? shutDown : null;
                assertThrows(RuntimeException.class, () -> callHook(hook, refusing, true), form);
                assertGated(fresh, fresh, form + ": a refused call leaves the add for a fallback execute");
            } else if (hook.getParameterCount() > 0
                    && (hook.getParameterTypes()[0] == java.util.concurrent.CompletableFuture.class
                    || hook.getParameterTypes()[0] == java.util.concurrent.CompletionStage.class)) {
                // No executor argument to refuse with, but a receiver whose own call throws.
                throwingReceivers++;
                AtomicInteger fresh = new AtomicInteger();
                add(fresh, 1, null);
                assertThrows(IllegalStateException.class, () -> callHook(hook, null, true, true), form);
                assertGated(fresh, fresh, form + ": a call its receiver threw from leaves the add for a fallback execute");
            }
        }
        assertEquals(66, forms, "56 stage forms, 4 runAsync and supplyAsync forms, 2 of completeAsync and 4 invoke forms");
        assertEquals(29, throwingReceivers, "completeAsync and the 28 stage forms with no executor argument, on either receiver type");
    }

    /** An invokeAny whose tasks all failed ran them: the add before it is answered, not put back (#2105 review). */
    @Test
    void anInvokeAnyThatFailsAfterRunningItsTasksAnswersTheAdd() {
        run();
        AtomicInteger counter = new AtomicInteger();
        java.util.concurrent.ExecutorService inline = inlineService(Runnable::run);
        add(counter, 1, null);
        assertThrows(java.util.concurrent.ExecutionException.class, () -> AgentConcurrencyUtilHooks.invokeAny(inline,
                List.of(() -> {
                    throw new IllegalStateException("fails");
                })));
        assertGated(null, counter, "an invokeAny that ran its tasks left the add for a later execute");
        MissedSignalDetector.agentScheduleThrew();
        assertGated(null, counter, "an invokeAny that ran its tasks left the set-aside add unanswered");
    }

    /**
     * Each invoke form answers the add before it only once it accepted tasks (#2105 review): no
     * tasks, or a timed invokeAll whose timeout has already elapsed, leaves the add for a fallback
     * execute; a failed task, a timeout and an interrupt come after the tasks were accepted and
     * answer it, on every form that can throw them; and an executor returning null from invokeAll
     * gets null back, the add answered by the tasks it was given.
     */
    @Test
    @org.junit.jupiter.api.Timeout(30) // a form that consumed the flag would block on the dropping executor
    void everyInvokeFormAnswersOnlyOnceItAcceptedTasks() throws Exception {
        run();
        java.util.concurrent.ExecutorService inline = inlineService(Runnable::run);
        java.util.concurrent.ExecutorService dropping = inlineService(task -> { });
        List<java.util.concurrent.Callable<Object>> fails = List.of(() -> {
            throw new IllegalStateException("fails");
        });
        List<java.util.concurrent.Callable<Object>> one = List.of(() -> "v");
        Class<java.util.concurrent.ExecutionException> failed = java.util.concurrent.ExecutionException.class;
        List<InvokeRow> accepted = List.of(
                new InvokeRow("invokeAny, a failed task", failed, () -> AgentConcurrencyUtilHooks.invokeAny(inline, fails)),
                new InvokeRow("timed invokeAny, a failed task", failed,
                        () -> AgentConcurrencyUtilHooks.invokeAny(inline, fails, 1, TimeUnit.HOURS)),
                new InvokeRow("timed invokeAny, a timeout", java.util.concurrent.TimeoutException.class,
                        () -> AgentConcurrencyUtilHooks.invokeAny(dropping, one, 1, TimeUnit.NANOSECONDS)),
                new InvokeRow("invokeAll, an interrupt", InterruptedException.class,
                        interrupted(() -> AgentConcurrencyUtilHooks.invokeAll(dropping, one))),
                new InvokeRow("timed invokeAll, an interrupt", InterruptedException.class,
                        interrupted(() -> AgentConcurrencyUtilHooks.invokeAll(dropping, one, 1, TimeUnit.HOURS))),
                new InvokeRow("invokeAny, an interrupt", InterruptedException.class,
                        interrupted(() -> AgentConcurrencyUtilHooks.invokeAny(dropping, one))),
                new InvokeRow("timed invokeAny, an interrupt", InterruptedException.class,
                        interrupted(() -> AgentConcurrencyUtilHooks.invokeAny(dropping, one, 1, TimeUnit.HOURS))));
        for (InvokeRow row : accepted) {
            AtomicInteger counter = new AtomicInteger();
            add(counter, 1, null);
            assertThrows(row.expected(), row.call()::call, row.name());
            assertGated(null, counter, row.name() + " left the add for a later execute");
            MissedSignalDetector.agentScheduleThrew();
            assertGated(null, counter, row.name() + " left the set-aside add unanswered");
        }

        java.util.concurrent.ExecutorService returnsNull = new java.util.concurrent.AbstractExecutorService() {
            @Override public <T> List<java.util.concurrent.Future<T>> invokeAll(
                    java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks) {
                return null;
            }
            @Override public void execute(Runnable command) { command.run(); }
            @Override public void shutdown() { }
            @Override public List<Runnable> shutdownNow() { return List.of(); }
            @Override public boolean isShutdown() { return false; }
            @Override public boolean isTerminated() { return false; }
            @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
        };
        AtomicInteger stubbed = new AtomicInteger();
        add(stubbed, 1, null);
        assertNull(AgentConcurrencyUtilHooks.invokeAll(returnsNull, one), "the executor's null is handed back");
        assertGated(null, stubbed, "the tasks were handed over, so the add is answered");

        try (java.util.concurrent.ExecutorService virtual = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
                java.util.concurrent.ForkJoinPool forkJoin = new java.util.concurrent.ForkJoinPool(1)) {
            for (java.util.concurrent.ExecutorService submitsFirst : List.of(virtual, forkJoin)) {
                AtomicInteger counter = new AtomicInteger();
                add(counter, 1, null);
                AgentConcurrencyUtilHooks.invokeAll(submitsFirst, one, 0, TimeUnit.NANOSECONDS);
                String name = submitsFirst.getClass().getSimpleName();
                assertGated(null, counter, name + " hands the tasks over before it reads the timeout: answered");
                MissedSignalDetector.agentScheduleThrew();
                assertGated(null, counter, name + " left the set-aside add unanswered");
            }
        }

        try (java.util.concurrent.ExecutorService single = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            AtomicInteger counter = new AtomicInteger();
            add(counter, 1, null);
            AgentConcurrencyUtilHooks.invokeAll(single, one, 0, TimeUnit.NANOSECONDS);
            assertGated(counter, counter, "newSingleThreadExecutor's pool hands nothing over once the timeout elapsed");
        }

        Map<String, java.util.concurrent.Callable<?>> none = new LinkedHashMap<>();
        none.put("invokeAll of no tasks", () -> AgentConcurrencyUtilHooks.invokeAll(inline, List.of()));
        none.put("timed invokeAll of no tasks", () -> AgentConcurrencyUtilHooks.invokeAll(inline, List.of(), 1, TimeUnit.HOURS));
        none.put("timed invokeAll with its timeout elapsed", () -> AgentConcurrencyUtilHooks.invokeAll(inline, one, 0, TimeUnit.NANOSECONDS));
        for (Map.Entry<String, java.util.concurrent.Callable<?>> form : none.entrySet()) {
            AtomicInteger counter = new AtomicInteger();
            add(counter, 1, null);
            form.getValue().call();
            assertGated(counter, counter, form.getKey() + ": the fallback execute is gated by the add");
        }
    }

    /** One invoke form, what it must throw, and the call. */
    private record InvokeRow(String name, Class<? extends Exception> expected, java.util.concurrent.Callable<?> call) {
    }

    /** {@return {@code call} run with the calling thread's interrupt flag set first, and clear after} */
    private static java.util.concurrent.Callable<?> interrupted(java.util.concurrent.Callable<?> call) {
        return () -> {
            Thread.currentThread().interrupt();
            try {
                return call.call();
            } finally {
                Thread.interrupted();
            }
        };
    }

    /** An invokeAny of no tasks accepted none: the add before it is left for a fallback execute (#2105 review). */
    @Test
    void anInvokeAnyOfNoTasksLeavesTheAddForAFallback() {
        run();
        AtomicInteger counter = new AtomicInteger();
        add(counter, 1, null);
        assertThrows(IllegalArgumentException.class,
                () -> AgentConcurrencyUtilHooks.invokeAny(inlineService(Runnable::run), List.of()));
        assertGated(counter, counter, "the fallback execute is gated by the add");
    }

    /** Asserts which counter an execute of a drain on {@code counter} is gated by now, and withdraws that gate. */
    private static void assertGated(AtomicInteger expected, AtomicInteger counter, String message) {
        Object gated = MissedSignalDetector.agentTaskScheduled(LOOP, new Drain(counter, 1, new CountDownLatch(0)));
        try {
            assertEquals(expected, gated, message);
        } finally {
            if (gated != null) {
                MissedSignalDetector.agentScheduleRefused(gated);
            }
        }
    }

    /**
     * Calls a stage or invoke hook with harmless arguments: a completed stage (a proxy that is no
     * {@code CompletableFuture} for a {@code CompletionStage} receiver, so the stage path runs) and
     * {@code executor} wherever an executor goes. A throw from inside comes out unwrapped.
     */
    private static void callHook(java.lang.reflect.Method hook, Executor executor, boolean refused) throws Exception {
        callHook(hook, executor, refused, false);
    }

    /**
     * As {@link #callHook(java.lang.reflect.Method, Executor, boolean)}, with a {@link
     * ThrowingStageFuture} receiver when {@code throwingReceiver} is set.
     */
    private static void callHook(java.lang.reflect.Method hook, Executor executor, boolean refused,
            boolean throwingReceiver) throws Exception {
        java.util.concurrent.CompletableFuture<Object> done = java.util.concurrent.CompletableFuture.completedFuture("v");
        // An exceptionally form runs its function, on the executor, only after a failure.
        boolean failed = hook.getName().startsWith("exceptionally");
        java.util.concurrent.CompletableFuture<Object> receiver;
        if (throwingReceiver) {
            receiver = new ThrowingStageFuture<>();
            if (failed) {
                receiver.completeExceptionally(new IllegalStateException("failed"));
            } else {
                receiver.complete("v");
            }
        } else {
            receiver = failed ? java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException("failed")) : done;
        }
        Class<?>[] types = hook.getParameterTypes();
        Object[] args = new Object[types.length];
        for (int i = 0; i < types.length; i++) {
            Class<?> type = types[i];
            if (type == java.util.concurrent.CompletableFuture.class) {
                args[i] = i == 0 ? receiver : done;
            } else if (type == java.util.concurrent.CompletionStage.class) {
                args[i] = i == 0 ? stageThatIsNoFuture(receiver) : done;
            } else if (type == java.util.function.Function.class) {
                args[i] = (java.util.function.Function<Object, Object>) x -> done;
            } else if (type == java.util.function.BiFunction.class) {
                args[i] = (java.util.function.BiFunction<Object, Object, Object>) (x, y) -> done;
            } else if (type == java.util.function.Consumer.class) {
                args[i] = (java.util.function.Consumer<Object>) x -> { };
            } else if (type == java.util.function.BiConsumer.class) {
                args[i] = (java.util.function.BiConsumer<Object, Object>) (x, y) -> { };
            } else if (type == Runnable.class) {
                args[i] = (Runnable) () -> { };
            } else if (type == java.util.function.Supplier.class) {
                args[i] = (java.util.function.Supplier<Object>) () -> "v";
            } else if (type == Executor.class) {
                args[i] = executor;
            } else if (type == java.util.concurrent.ExecutorService.class) {
                args[i] = refused ? executor : inlineService(executor);
            } else if (type == java.util.Collection.class) {
                args[i] = List.of((java.util.concurrent.Callable<Object>) () -> "v");
            } else if (type == long.class) {
                args[i] = 1L;
            } else if (type == TimeUnit.class) {
                args[i] = TimeUnit.HOURS;
            } else {
                throw new AssertionError(hook + ": no harmless argument for " + type);
            }
        }
        try {
            hook.invoke(null, args);
        } catch (java.lang.reflect.InvocationTargetException e) {
            if (e.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw e;
        }
    }

    /**
     * A future whose every stage method throws, as a subclass's may: each one makes its dependent
     * with {@code newIncompleteFuture()} first. A refusing executor would not do, since the JDK's
     * {@code *Async} forms fail the stage they return on a refusal and throw nothing.
     */
    private static final class ThrowingStageFuture<T> extends java.util.concurrent.CompletableFuture<T> {
        @Override
        public <U> java.util.concurrent.CompletableFuture<U> newIncompleteFuture() {
            throw new IllegalStateException("this future makes no dependents");
        }

        /** What completeAsync asks for; it makes no dependent. */
        @Override
        public Executor defaultExecutor() {
            throw new IllegalStateException("this future has no executor");
        }
    }

    /** {@return a CompletionStage that delegates to {@code future} but is no CompletableFuture} */
    @SuppressWarnings("unchecked")
    private static java.util.concurrent.CompletionStage<Object> stageThatIsNoFuture(java.util.concurrent.CompletableFuture<Object> future) {
        return (java.util.concurrent.CompletionStage<Object>) java.lang.reflect.Proxy.newProxyInstance(
                MissedSignalDrainTest.class.getClassLoader(),
                new Class<?>[] {java.util.concurrent.CompletionStage.class},
                (proxy, method, methodArgs) -> {
                    try {
                        return method.invoke(future, methodArgs);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    /** {@return an executor service whose execute hands each task to {@code executor}} */
    private static java.util.concurrent.ExecutorService inlineService(Executor executor) {
        return new java.util.concurrent.AbstractExecutorService() {
            @Override public void execute(Runnable command) { executor.execute(command); }
            @Override public void shutdown() { }
            @Override public List<Runnable> shutdownNow() { return List.of(); }
            @Override public boolean isShutdown() { return false; }
            @Override public boolean isTerminated() { return false; }
            @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
        };
    }

    /**
     * A delayed schedule of another task, a timeout of the drain's own class among them, after an
     * add that found the counter counted neither withdraws nor disqualifies the gate (#2105 review):
     * the stalled drain is still reported.
     */
    @Test
    void aDelayedScheduleOfAnotherTaskLeavesTheGateJudged() throws InterruptedException {
        ScheduledThreadPoolExecutor queuesNothing = queuesNothing();
        try {
            MissedSignalDetector run = run();
            AtomicInteger counter = new AtomicInteger();
            Runnable drain = () -> add(counter, -1, null);
            add(counter, 1, run);
            schedule(drain, run);
            add(counter, 1, run);
            add(counter, 1, run);
            onAnotherThread(drain);                  // takes 1 of 3 and returns
            add(counter, 1, run);                    // finds 2: schedules no drain, only a timeout
            AgentConcurrencyUtilHooks.schedule(queuesNothing, () -> { }, 1, TimeUnit.HOURS);

            List<String> found = findings(run);
            assertEquals(1, found.size(), "the timeout lambda is no drain of this counter: " + found);
            assertTrue(found.get(0).contains(" holds 3,"), found.get(0));
        } finally {
            queuesNothing.shutdownNow();
        }
    }

    /** {@return a drain made by one lambda expression, so every drain it returns shares one hidden class} */
    private static Runnable lambdaDrain(AtomicInteger counter) {
        return () -> add(counter, -1, null);
    }

    /**
     * A lambda drain re-arming itself with a delay defers its own gate only: a sibling of the same
     * lambda expression that was abandoned is still reported (#2105 review).
     */
    @Test
    void aSiblingLambdaDrainStaysJudgedWhenAnotherReArms() throws InterruptedException {
        ScheduledThreadPoolExecutor queuesNothing = queuesNothing();
        try {
            MissedSignalDetector run = run();
            AtomicInteger abandonedCounter = new AtomicInteger();
            Runnable abandoned = lambdaDrain(abandonedCounter);
            add(abandonedCounter, 1, run);
            schedule(abandoned, run);
            for (int i = 0; i < 3; i++) {
                add(abandonedCounter, 1, run);
            }
            AtomicInteger backingOffCounter = new AtomicInteger();
            Runnable backingOff = lambdaDrain(backingOffCounter);
            add(backingOffCounter, 1, run);
            schedule(backingOff, run);
            add(backingOffCounter, 1, run);
            add(backingOffCounter, 1, run);
            onAnotherThread(() -> {                  // one pool thread runs both
                abandoned.run();                     // takes 1 of 4 and never comes back
                backingOff.run();                    // takes 1 of 3, then backs off for an hour
                AgentConcurrencyUtilHooks.schedule(queuesNothing, lambdaDrain(backingOffCounter), 1, TimeUnit.HOURS);
            });

            List<String> found = findings(run);
            assertEquals(1, found.size(), "only the abandoned sibling: " + found);
            assertTrue(found.get(0).contains(" holds 3,"), found.get(0));
        } finally {
            queuesNothing.shutdownNow();
        }
    }

    /**
     * A delayed schedule of another task of the drain's class, on the thread that took from it but
     * after that thread published, is no re-arm: the gate stays judged (#2105 review).
     */
    @Test
    void aTimeoutScheduledByTheDrainingThreadAfterAPublishLeavesTheGateJudged() throws InterruptedException {
        ScheduledThreadPoolExecutor queuesNothing = queuesNothing();
        try {
            MissedSignalDetector run = run();
            AtomicInteger counter = new AtomicInteger();
            Runnable drain = lambdaDrain(counter);
            add(counter, 1, run);
            schedule(drain, run);
            add(counter, 1, run);
            add(counter, 1, run);
            onAnotherThread(() -> {
                drain.run();                         // takes 1 of 3 and returns
                add(counter, 1, run);                // a later publish on the same thread finds 2
                AgentConcurrencyUtilHooks.schedule(queuesNothing, () -> { }, 1, TimeUnit.HOURS);
            });

            List<String> found = findings(run);
            assertEquals(1, found.size(), "the timeout is no re-arm: " + found);
            assertTrue(found.get(0).contains(" holds 3,"), found.get(0));
        } finally {
            queuesNothing.shutdownNow();
        }
    }

    /**
     * A drain pass that takes, counts on an unrelated counter and dispatches the item, then re-arms
     * with a fresh lambda, is still re-arming: its gate is deferred (#2105 review).
     */
    @Test
    void aReArmAfterUnrelatedAddsAndDispatchesIsDeferred() throws InterruptedException {
        ScheduledThreadPoolExecutor queuesNothing = queuesNothing();
        try {
            MissedSignalDetector run = run();
            AtomicInteger counter = new AtomicInteger();
            Runnable drain = lambdaDrain(counter);
            add(counter, 1, run);
            schedule(drain, run);
            add(counter, 1, run);
            add(counter, 1, run);
            onAnotherThread(() -> {
                drain.run();                         // takes 1 of 3
                add(new AtomicInteger(), 1, run);    // a statistics counter, no gate
                AgentConcurrencyUtilHooks.submit(queuesNothing, () -> null); // hands the item on
                schedule(unrelatedTask(), run);      // an execute no add gates
                AgentConcurrencyUtilHooks.schedule(queuesNothing, lambdaDrain(counter), 1, TimeUnit.HOURS);
            });
            assertEquals(List.of(), findings(run), "the pass re-armed its own drain");
        } finally {
            queuesNothing.shutdownNow();
        }
    }

    /**
     * A thread that took from one drain and abandoned it, then opens another drain of the same class
     * with its first publish, is no longer in the first drain's pass: a timeout it schedules next does
     * not defer the abandoned one (#2105 review).
     */
    @Test
    void aTimeoutAfterOpeningAnotherDrainOfTheSameClassLeavesTheAbandonedOneJudged() throws InterruptedException {
        ScheduledThreadPoolExecutor queuesNothing = queuesNothing();
        try {
            MissedSignalDetector run = run();
            AtomicInteger abandonedCounter = new AtomicInteger();
            Runnable abandoned = lambdaDrain(abandonedCounter);
            add(abandonedCounter, 1, run);
            schedule(abandoned, run);
            add(abandonedCounter, 1, run);
            add(abandonedCounter, 1, run);
            AtomicInteger nextCounter = new AtomicInteger();
            onAnotherThread(() -> {
                abandoned.run();                     // takes 1 of 3 and never comes back
                add(nextCounter, 1, run);            // the first publish to another drain
                schedule(lambdaDrain(nextCounter), run);
                AgentConcurrencyUtilHooks.schedule(queuesNothing, unrelatedTask(), 1, TimeUnit.HOURS);
            });

            List<String> found = findings(run);
            assertTrue(found.stream().anyMatch(f -> f.contains(" holds 2,")), "the abandoned drain: " + found);
        } finally {
            queuesNothing.shutdownNow();
        }
    }

    /** A take remembers its gate weakly: the thread keeps no counter alive by it (#2105 review). */
    @Test
    void aTakeKeepsNoCounterAlive() throws InterruptedException {
        run();
        AtomicInteger counter = new AtomicInteger();
        java.lang.ref.WeakReference<AtomicInteger> probe = new java.lang.ref.WeakReference<>(counter);
        MissedSignalDetector.agentCounterAdded(counter, counter.getAndIncrement(), 1); // from 0
        assertEquals(counter, MissedSignalDetector.agentTaskScheduled(LOOP, unrelatedTask()));
        MissedSignalDetector.agentCounterAdded(counter, counter.getAndDecrement(), -1); // the take, on this thread
        counter = null; // NOPMD NullAssignment - the counter must become unreachable
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (probe.get() != null && System.nanoTime() < deadline) {
            System.gc();
            Thread.sleep(10);
        }
        assertNull(probe.get(), "the thread's taken slot kept the counter alive");
    }

    /** {@return a no-op task written in this class, so it is declared where the lambda drains are} */
    private static Runnable unrelatedTask() {
        return () -> { };
    }

    /**
     * Every schedule that gates no drain puts the add before it back when the executor refuses it,
     * so a fallback execute in the caller's catch is gated by it (#2105 review). The common-pool
     * forms cannot be refused and are not listed.
     */
    @Test
    void aRefusedScheduleOfEveryFormLeavesTheAddForAFallback() {
        ScheduledThreadPoolExecutor shutDown = new ScheduledThreadPoolExecutor(1);
        shutDown.shutdownNow();
        Map<String, Runnable> forms = new LinkedHashMap<>();
        forms.put("submit(Callable)", () -> AgentConcurrencyUtilHooks.submit(shutDown, () -> null));
        forms.put("schedule(Callable)", () -> AgentConcurrencyUtilHooks.schedule(shutDown, () -> null, 1, TimeUnit.MILLISECONDS));
        forms.put("scheduleAtFixedRate", () -> AgentConcurrencyUtilHooks.scheduleAtFixedRate(shutDown, unrelatedTask(), 1, 1, TimeUnit.MILLISECONDS));
        forms.put("scheduleWithFixedDelay", () -> AgentConcurrencyUtilHooks.scheduleWithFixedDelay(shutDown, unrelatedTask(), 1, 1, TimeUnit.MILLISECONDS));
        forms.put("supplyAsync(Supplier, Executor)", () -> AgentConcurrencyUtilHooks.supplyAsync(() -> null, shutDown));
        forms.put("runAsync(Runnable, Executor)", () -> AgentConcurrencyUtilHooks.runAsync(unrelatedTask(), shutDown));
        run();
        for (Map.Entry<String, Runnable> form : forms.entrySet()) {
            AtomicInteger counter = new AtomicInteger();
            Drain drain = new Drain(counter, 1, new CountDownLatch(0));
            add(counter, 1, null);
            assertThrows(RuntimeException.class, form.getValue()::run, form.getKey());
            Object gated = MissedSignalDetector.agentTaskScheduled(LOOP, drain);
            try {
                assertEquals(counter, gated, form.getKey() + ": the fallback execute is gated by the add");
            } finally {
                if (gated != null) {
                    MissedSignalDetector.agentScheduleRefused(gated);
                }
            }
        }
    }

    /** A lambda drain's gate is not deferred by a delayed task object of another class (#2105 review). */
    @Test
    void aLambdaDrainIsNotDeferredByATaskOfAnotherClass() throws InterruptedException {
        ScheduledThreadPoolExecutor queuesNothing = queuesNothing();
        try {
            MissedSignalDetector run = run();
            AtomicInteger counter = new AtomicInteger();
            Runnable drain = lambdaDrain(counter);
            add(counter, 1, run);
            schedule(drain, run);
            add(counter, 1, run);
            add(counter, 1, run);
            onAnotherThread(() -> {
                drain.run();
                AgentConcurrencyUtilHooks.schedule(queuesNothing, new Drain(new AtomicInteger(), 1,
                        new CountDownLatch(0)), 1, TimeUnit.HOURS);
            });

            assertEquals(1, findings(run).size(), "a Drain object is not the lambda drain re-arming");
        } finally {
            queuesNothing.shutdownNow();
        }
    }

    /**
     * A task an executor runs inline during a Callable submit cannot take the add before the submit
     * for its own execute (#2105 review).
     */
    @Test
    void aTaskRunInlineDuringASubmitDoesNotTakeTheAddBeforeIt() {
        run();
        AtomicInteger counter = new AtomicInteger();
        AtomicReference<Object> gatedInside = new AtomicReference<>();
        java.util.concurrent.ExecutorService inline = new java.util.concurrent.AbstractExecutorService() {
            @Override public void execute(Runnable command) { command.run(); }
            @Override public void shutdown() { }
            @Override public List<Runnable> shutdownNow() { return List.of(); }
            @Override public boolean isShutdown() { return false; }
            @Override public boolean isTerminated() { return false; }
            @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
        };
        add(counter, 1, null);
        AgentConcurrencyUtilHooks.submit(inline, () -> {
            gatedInside.set(MissedSignalDetector.agentTaskScheduled(LOOP, new Drain(counter, 1, new CountDownLatch(0))));
            return null;
        });
        try {
            assertNull(gatedInside.get(), "the inline task's execute is not gated by the add before the submit");
        } finally {
            if (gatedInside.get() != null) {
                MissedSignalDetector.agentScheduleRefused(gatedInside.get());
            }
        }
    }

    /** A re-arm with a fresh task object of the drain's class defers the gate the thread took from (#2105 review). */
    @Test
    void aReArmWithAFreshTaskObjectIsDeferred() throws InterruptedException {
        ScheduledThreadPoolExecutor queuesNothing = queuesNothing();
        try {
            MissedSignalDetector run = run();
            AtomicInteger counter = new AtomicInteger();
            Drain drain = produce(counter, 3, 1, run);
            onAnotherThread(() -> {
                drain.run();
                AgentConcurrencyUtilHooks.schedule(queuesNothing, new Drain(counter, 1, new CountDownLatch(0)),
                        1, TimeUnit.HOURS);
            });
            assertEquals(List.of(), findings(run), "the drain re-armed itself through a new task object");
        } finally {
            queuesNothing.shutdownNow();
        }
    }

    /**
     * Waits until {@code scheduler}'s one thread has left the task it runs, so a pass that counted
     * down its latch is no longer on a stack when the run is analysed: a thread inside a lambda of
     * this class keeps any lambda gate of it from being judged.
     */
    static void settled(ScheduledThreadPoolExecutor scheduler) {
        try {
            scheduler.submit(() -> { }).get(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * A drain whose later pass backs off before taking anything, re-arming with a fresh lambda each
     * time (#2148). Pass 1 is started by execute, takes one and re-arms after 50 ms; pass 2, that
     * re-arm, takes nothing and re-arms for an hour.
     */
    static Runnable backingOffDrain(ScheduledExecutorService scheduler, AtomicInteger counter, AtomicInteger passes,
            CountDownLatch backedOff, AtomicReference<ScheduledFuture<?>> lastReArm) {
        Runnable[] drain = new Runnable[1];
        drain[0] = () -> {
            if (passes.incrementAndGet() == 1) {
                add(counter, -1, null);
                AgentConcurrencyUtilHooks.schedule(scheduler, () -> drain[0].run(), 50, TimeUnit.MILLISECONDS);
            } else {
                lastReArm.set(AgentConcurrencyUtilHooks.schedule(scheduler, () -> drain[0].run(), 1, TimeUnit.HOURS));
                backedOff.countDown();
            }
        };
        return drain[0];
    }

    /** A pass that backs off before taking anything still defers its own gate (#2148). */
    @Test
    void aPassThatBacksOffBeforeTakingDefersItsGate() throws InterruptedException {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        try {
            MissedSignalDetector run = run();
            AtomicInteger counter = new AtomicInteger();
            CountDownLatch backedOff = new CountDownLatch(1);
            AtomicReference<ScheduledFuture<?>> lastReArm = new AtomicReference<>();
            Runnable drain = backingOffDrain(scheduler, counter, new AtomicInteger(), backedOff, lastReArm);
            add(counter, 1, run);
            AgentConcurrencyUtilHooks.execute(scheduler, drain);
            run.agentWatch(counter);
            add(counter, 1, run);
            add(counter, 1, run);
            assertTrue(backedOff.await(10, TimeUnit.SECONDS), "pass 2 never ran");
            Thread.sleep(100);                       // past pass 1's 50 ms deferral
            assertEquals(List.of(), findings(run), "pass 2 re-armed the drain for an hour before taking anything");
            assertTrue(String.valueOf(lastReArm.get()).contains("MissedSignalDrainTest$$Lambda"),
                    "the re-arm's future still names the caller's task: " + lastReArm.get());
        } finally {
            scheduler.shutdownNow();
        }
    }

    /**
     * The same on schedulers that may not be handed a wrapper, so no pass knows its gate (#2156): a
     * drain given to one by execute, by submit or by an immediate schedule, and one whose first pass
     * is known but whose re-arm goes to one.
     */
    @Test
    void aPassThatBacksOffOnASchedulerThatMayNotBeWrappedForDefersItsGate() throws InterruptedException {
        Decorating scheduler = new Decorating();
        ScheduledThreadPoolExecutor jdks = new ScheduledThreadPoolExecutor(1);
        List<java.util.function.Consumer<Runnable>> handOffs = List.of(
                drain -> AgentConcurrencyUtilHooks.execute(scheduler, drain),
                drain -> AgentConcurrencyUtilHooks.submit(scheduler, drain),
                drain -> AgentConcurrencyUtilHooks.submit(scheduler, drain, "result"),
                drain -> AgentConcurrencyUtilHooks.schedule(scheduler, drain, 0, TimeUnit.MILLISECONDS),
                drain -> AgentConcurrencyUtilHooks.execute(jdks, drain));
        try {
            for (int i = 0; i < handOffs.size(); i++) {
                MissedSignalDetector run = run();
                AtomicInteger counter = new AtomicInteger();
                CountDownLatch backedOff = new CountDownLatch(1);
                Runnable drain = backingOffDrain(scheduler, counter, new AtomicInteger(), backedOff, new AtomicReference<>());
                add(counter, 1, run);
                handOffs.get(i).accept(drain);
                run.agentWatch(counter);
                add(counter, 1, run);
                add(counter, 1, run);
                assertTrue(backedOff.await(10, TimeUnit.SECONDS), "pass 2 never ran, form " + i);
                Thread.sleep(100);                       // past pass 1's 50 ms deferral
                settled(scheduler);
                assertEquals(List.of(), findings(run), "pass 2 re-armed the drain for an hour, form " + i);
            }
        } finally {
            scheduler.shutdownNow();
            jdks.shutdownNow();
        }
    }

    /**
     * There too a drain that never comes back is reported: when nothing re-arms it, when only another
     * class schedules a timeout, and, past the limit, when a timeout of its own class keeps being
     * scheduled (#2156).
     */
    @Test
    void anAbandonedDrainOnASchedulerThatMayNotBeWrappedForIsReported() throws InterruptedException {
        Decorating scheduler = new Decorating();
        ScheduledThreadPoolExecutor queuesNothing = queuesNothing();
        try {
            MissedSignalDetector run = new MissedSignalDetector(Duration.ZERO, Duration.ofMillis(200));
            AtomicInteger counter = new AtomicInteger();
            CountDownLatch took = new CountDownLatch(1);
            Runnable drain = () -> {
                add(counter, -1, null);                  // takes 1 of 3 and never comes back
                took.countDown();
            };
            add(counter, 1, run);
            AgentConcurrencyUtilHooks.execute(scheduler, drain);
            run.agentWatch(counter);
            add(counter, 2, run);
            assertTrue(took.await(10, TimeUnit.SECONDS), "the drain never ran");
            settled(scheduler);
            AgentConcurrencyUtilHooks.schedule(queuesNothing, Timeouts.timeout(), 1, TimeUnit.HOURS);
            assertEquals(1, findings(run).size(), "a timeout of another class re-arms nothing");

            AgentConcurrencyUtilHooks.schedule(queuesNothing, () -> { }, 1, TimeUnit.HOURS);
            assertEquals(List.of(), findings(run), "a task of the drain's class may be its re-arm");
            Thread.sleep(250);                           // past the 200 ms limit
            assertEquals(1, findings(run).size(), "but only up to the limit");

            // Schedules made outside any pass, each come due before the next, are no re-arms of this
            // drain to count (#2148 review): it stays an abandoned drain, not one that kept re-arming.
            AgentConcurrencyUtilHooks.schedule(queuesNothing, () -> { }, 10, TimeUnit.MILLISECONDS);
            Thread.sleep(40);
            AgentConcurrencyUtilHooks.schedule(queuesNothing, () -> { }, 1, TimeUnit.HOURS);
            Thread.sleep(250);                           // past the limit again
            assertEquals(1, findings(run).size(), "an unseen gate counts no stranger's schedule as its re-arm");
        } finally {
            scheduler.shutdownNow();
            queuesNothing.shutdownNow();
        }
    }

    /**
     * The same, beside a sibling of the same lambda expression that was abandoned: the sibling is
     * still reported, so the deferral follows the pass's own drain, not its class (#2148).
     */
    @Test
    void aSiblingStaysJudgedBesideAPassThatBacksOffBeforeTaking() throws InterruptedException {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        ScheduledThreadPoolExecutor queuesNothing = queuesNothing();
        try {
            MissedSignalDetector run = run();
            AtomicInteger abandonedCounter = new AtomicInteger();
            // Pass 1 takes one and re-arms on a scheduler that drops it: the sibling never comes back.
            Runnable abandoned = backingOffDrain(queuesNothing, abandonedCounter, new AtomicInteger(),
                    new CountDownLatch(1), new AtomicReference<>());
            add(abandonedCounter, 1, run);
            schedule(abandoned, run);
            for (int i = 0; i < 3; i++) {
                add(abandonedCounter, 1, run);
            }
            onAnotherThread(abandoned);
            AtomicInteger counter = new AtomicInteger();
            CountDownLatch backedOff = new CountDownLatch(1);
            Runnable drain = backingOffDrain(scheduler, counter, new AtomicInteger(), backedOff, new AtomicReference<>());
            add(counter, 1, run);
            AgentConcurrencyUtilHooks.execute(scheduler, drain);
            run.agentWatch(counter);
            add(counter, 1, run);
            add(counter, 1, run);
            assertTrue(backedOff.await(10, TimeUnit.SECONDS), "pass 2 never ran");
            Thread.sleep(100);
            List<String> found = findings(run);
            assertEquals(1, found.size(), "only the abandoned sibling: " + found);
            assertTrue(found.get(0).contains(" holds 3,"), found.get(0));
        } finally {
            scheduler.shutdownNow();
            queuesNothing.shutdownNow();
        }
    }

    /** A timeout made in another class, which a drain's pass may schedule beside its re-arm. */
    static final class Timeouts {
        private Timeouts() {
        }

        static Runnable timeout() {
            return () -> { };
        }
    }

    /** Each round's pass is scheduled with a new lambda object, as {@code execute(this::drain)} does (#2148 review). */
    @Test
    void aDrainScheduledWithANewObjectEachRoundKeepsItsGate() throws InterruptedException {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        try {
            MissedSignalDetector run = run();
            AtomicInteger counter = new AtomicInteger();
            CountDownLatch firstRound = new CountDownLatch(1);
            CountDownLatch backedOff = new CountDownLatch(1);
            AtomicInteger rounds = new AtomicInteger();
            Runnable[] drain = new Runnable[1];
            drain[0] = () -> {
                if (rounds.incrementAndGet() == 1) {
                    add(counter, -1, null);              // round 1 drains all
                    // and schedules a timeout of another class, which ends this thread's take window
                    AgentConcurrencyUtilHooks.schedule(scheduler, Timeouts.timeout(), 1, TimeUnit.HOURS);
                    firstRound.countDown();
                } else {                                 // round 2 backs off before taking
                    AgentConcurrencyUtilHooks.schedule(scheduler, () -> drain[0].run(), 1, TimeUnit.HOURS);
                    backedOff.countDown();
                }
            };
            add(counter, 1, run);
            AgentConcurrencyUtilHooks.execute(scheduler, () -> drain[0].run());
            run.agentWatch(counter);
            assertTrue(firstRound.await(10, TimeUnit.SECONDS), "round 1 never ran");
            add(counter, 1, run);                        // finds 0: round 2, through another new object
            AgentConcurrencyUtilHooks.execute(scheduler, () -> drain[0].run());
            add(counter, 1, run);
            assertTrue(backedOff.await(10, TimeUnit.SECONDS), "round 2 never ran");
            settled(scheduler);
            assertEquals(List.of(), findings(run), "round 2 re-armed the drain before taking");
        } finally {
            scheduler.shutdownNow();
        }
    }

    /** A pass that takes, hands its item to a gated downstream counter, then re-arms (#2148). */
    @Test
    void aPassThatHandsItsItemDownstreamThenReArmsDefersItsGate() throws InterruptedException {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        try {
            MissedSignalDetector run = run();
            AtomicInteger downstream = new AtomicInteger();
            add(downstream, 1, run);
            schedule(lambdaDrain(downstream), run);      // downstream is a gate already
            AtomicInteger counter = new AtomicInteger();
            CountDownLatch passed = new CountDownLatch(1);
            Runnable[] drain = new Runnable[1];
            drain[0] = () -> {
                add(counter, -1, null);
                add(downstream, 1, null);                // an add to a gated counter: ends the take window
                AgentConcurrencyUtilHooks.schedule(scheduler, () -> drain[0].run(), 1, TimeUnit.HOURS);
                passed.countDown();
            };
            add(counter, 1, run);
            AgentConcurrencyUtilHooks.execute(scheduler, drain[0]);
            run.agentWatch(counter);
            add(counter, 1, run);
            add(counter, 1, run);
            assertTrue(passed.await(10, TimeUnit.SECONDS), "the pass never ran");
            settled(scheduler);
            assertEquals(List.of(), findings(run), "the pass re-armed the drain after a gated hand-off");
        } finally {
            scheduler.shutdownNow();
        }
    }

    /** A pass that takes, schedules a timeout declared elsewhere, then re-arms (#2148). */
    @Test
    void aPassThatSchedulesATimeoutThenReArmsDefersItsGate() throws InterruptedException {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        try {
            MissedSignalDetector run = run();
            AtomicInteger counter = new AtomicInteger();
            CountDownLatch passed = new CountDownLatch(1);
            Runnable[] drain = new Runnable[1];
            drain[0] = () -> {
                add(counter, -1, null);
                AgentConcurrencyUtilHooks.schedule(scheduler, Timeouts.timeout(), 1, TimeUnit.HOURS);
                AgentConcurrencyUtilHooks.schedule(scheduler, () -> drain[0].run(), 1, TimeUnit.HOURS);
                passed.countDown();
            };
            add(counter, 1, run);
            AgentConcurrencyUtilHooks.execute(scheduler, drain[0]);
            run.agentWatch(counter);
            add(counter, 1, run);
            add(counter, 1, run);
            assertTrue(passed.await(10, TimeUnit.SECONDS), "the pass never ran");
            settled(scheduler);
            assertEquals(List.of(), findings(run), "the pass re-armed the drain after scheduling a timeout");
        } finally {
            scheduler.shutdownNow();
        }
    }

    /**
     * A heartbeat declared in the drain's class, rescheduling itself, beside a drain that took once
     * and was abandoned: it cannot be told from a re-arm, so it defers the gate, but only up to the
     * run's pass deferral limit past the last take (#2148 review). Under the default 2 s it hides
     * the drain for that long, the false negative the limit bounds.
     */
    @Test
    void aHeartbeatOfTheDrainsClassDefersAnAbandonedDrainOnlyUpToTheLimit() throws InterruptedException {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        try {
            MissedSignalDetector bounded = new MissedSignalDetector(Duration.ZERO, Duration.ofMillis(200));
            AtomicInteger counter = new AtomicInteger();
            CountDownLatch beating = new CountDownLatch(8);
            Runnable[] beat = new Runnable[1];
            beat[0] = () -> {
                beating.countDown();
                AgentConcurrencyUtilHooks.schedule(scheduler, () -> beat[0].run(), 25, TimeUnit.MILLISECONDS);
            };
            Runnable drain = () -> {
                add(counter, -1, null);                  // takes 1 of 3 and never comes back
                AgentConcurrencyUtilHooks.schedule(scheduler, beat[0], 25, TimeUnit.MILLISECONDS);
            };
            add(counter, 1, bounded);
            AgentConcurrencyUtilHooks.execute(scheduler, drain);
            bounded.agentWatch(counter);
            add(counter, 1, bounded);
            add(counter, 1, bounded);
            assertTrue(beating.await(10, TimeUnit.SECONDS), "the heartbeat never ran");
            Thread.sleep(300);                           // past the 200 ms limit, still beating
            // A look that catches the scheduler inside a beat, a task of the drain's class, finds the
            // drain running and excuses it. On Windows the sleep and the 25 ms beats wake on one timer
            // tick, so that look came first in 3 of 4 runs: look again until one falls between beats.
            // Without the limit every look defers, since the beats keep re-arming.
            MissedSignalDetector.MissedSignalReport report = bounded.analyze();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (report.reArmingDrains.isEmpty() && System.nanoTime() - deadline < 0) {
                Thread.sleep(7);
                report = bounded.analyze();
            }
            assertEquals(1, report.reArmingDrains.size(), "the limit ends the heartbeat's deferral: " + report);
            assertEquals(List.of(), report.abandonedDrains, "a drain whose class keeps re-arming is reported as "
                    + "one, since a back-off and a heartbeat beside an abandoned drain look alike (#2148)");
            assertEquals(Duration.ofSeconds(2), MissedSignalDetector.DRAIN_PASS_DEFERRAL_LIMIT,
                    "by default the heartbeat hides the drain for one more stall period: the bound, not a cure");
            assertEquals(Duration.ofSeconds(2).toNanos(), new MissedSignalDetector().drainPassDeferralLimitNanos,
                    "the detector the registry builds takes the default");
        } finally {
            scheduler.shutdownNow();
        }
    }

    /**
     * The issue's own shape (#2148): a drain that took once and then keeps backing off, re-arming
     * itself with a fresh lambda each pass and taking nothing, past the run's pass deferral limit. It
     * is reported as a drain that kept re-arming, at a lower severity than one that was abandoned,
     * since a heartbeat of its class beside an abandoned drain reads the same.
     */
    @Test
    void aDrainThatKeepsBackingOffPastTheLimitIsReportedAsReArming() throws InterruptedException {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        try {
            MissedSignalDetector run = new MissedSignalDetector(Duration.ZERO, Duration.ofMillis(200));
            AtomicInteger counter = new AtomicInteger();
            AtomicInteger passes = new AtomicInteger();
            CountDownLatch backedOff = new CountDownLatch(6);
            Runnable[] drain = new Runnable[1];
            drain[0] = () -> {
                if (passes.incrementAndGet() == 1) {
                    add(counter, -1, null);              // takes 1 of 3, then backs off for good
                } else {
                    backedOff.countDown();
                }
                AgentConcurrencyUtilHooks.schedule(scheduler, () -> drain[0].run(), 20, TimeUnit.MILLISECONDS);
            };
            add(counter, 1, run);
            AgentConcurrencyUtilHooks.execute(scheduler, drain[0]);
            run.agentWatch(counter);
            add(counter, 1, run);
            add(counter, 1, run);
            assertTrue(backedOff.await(10, TimeUnit.SECONDS), "the drain never backed off");
            Thread.sleep(250);                           // past the 200 ms limit, still backing off
            MissedSignalDetector.MissedSignalReport report = run.analyze();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (report.reArmingDrains.isEmpty() && System.nanoTime() - deadline < 0) {
                Thread.sleep(7);                         // a look inside a pass excuses the drain
                report = run.analyze();
            }
            assertEquals(List.of(), report.abandonedDrains, "it keeps coming back, so it was not abandoned: " + report);
            assertEquals(1, report.reArmingDrains.size(), "but it has taken nothing past the limit: " + report);
            assertTrue(report.reArmingDrains.get(0).contains("kept re-arming itself"), report.reArmingDrains.get(0));
            assertEquals(List.of(IssueSeverity.MEDIUM), report.structuredViolations.stream()
                    .map(se.deversity.asynctest.report.Violation::severity).toList(),
                    "a back-off is no lost wake-up, so it does not rank with one");
            assertTrue(report.hasIssues());
            assertTrue(report.toString().contains("Drains that kept re-arming without taking"), report.toString());
            assertTrue(IssueSeverity.markedIn(report.toString()).isEmpty(),
                    "the text marks no severity, so it cannot rank an abandoned drain beside it lower");
        } finally {
            scheduler.shutdownNow();
        }
    }

    /**
     * A drain that backed off for a while and then gave up, returning with work counted and no re-arm
     * due, is abandoned again once its last re-arm is a limit's length behind (#2148 review): what it
     * did before giving up says nothing about the drain now.
     */
    @Test
    void aDrainThatBackedOffThenGaveUpIsAbandoned() throws InterruptedException {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        try {
            MissedSignalDetector run = new MissedSignalDetector(Duration.ZERO, Duration.ofMillis(200));
            AtomicInteger counter = new AtomicInteger();
            AtomicInteger passes = new AtomicInteger();
            CountDownLatch gaveUp = new CountDownLatch(1);
            Runnable[] drain = new Runnable[1];
            drain[0] = () -> {
                int pass = passes.incrementAndGet();
                if (pass == 1) {
                    add(counter, -1, null);              // takes 1 of 3
                }
                if (pass < 20) {
                    AgentConcurrencyUtilHooks.schedule(scheduler, () -> drain[0].run(), 20, TimeUnit.MILLISECONDS);
                } else {
                    gaveUp.countDown();                  // returns with 2 counted and nothing scheduled
                }
            };
            add(counter, 1, run);
            AgentConcurrencyUtilHooks.execute(scheduler, drain[0]);
            run.agentWatch(counter);
            add(counter, 1, run);
            add(counter, 1, run);
            assertTrue(gaveUp.await(10, TimeUnit.SECONDS), "the drain never gave up");
            settled(scheduler);
            Thread.sleep(250);                           // its last re-arm is past the 200 ms limit
            MissedSignalDetector.MissedSignalReport report = run.analyze();
            assertEquals(1, report.abandonedDrains.size(), "it re-arms no more: " + report);
            assertEquals(List.of(), report.reArmingDrains, "its back-off ended before the analysis: " + report);
        } finally {
            scheduler.shutdownNow();
        }
    }

    /**
     * A last pass that takes, schedules two timers of the drain's class at once and returns with work
     * counted re-armed once, not twice (#2148 review): it is an abandoned drain, at the severity of one.
     */
    @Test
    void twoTimersOfOnePassAreOneReArm() throws InterruptedException {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        try {
            MissedSignalDetector run = new MissedSignalDetector(Duration.ZERO, Duration.ofMillis(200));
            AtomicInteger counter = new AtomicInteger();
            CountDownLatch took = new CountDownLatch(1);
            Runnable drain = () -> {
                add(counter, -1, null);                  // takes 1 of 3 and never comes back
                AgentConcurrencyUtilHooks.schedule(scheduler, () -> { }, 300, TimeUnit.MILLISECONDS);
                AgentConcurrencyUtilHooks.schedule(scheduler, () -> { }, 400, TimeUnit.MILLISECONDS);
                took.countDown();
            };
            add(counter, 1, run);
            AgentConcurrencyUtilHooks.execute(scheduler, drain);
            run.agentWatch(counter);
            add(counter, 1, run);
            add(counter, 1, run);
            assertTrue(took.await(10, TimeUnit.SECONDS), "the drain never ran");
            Thread.sleep(550);                           // both timers ran, past the 200 ms limit
            settled(scheduler);
            MissedSignalDetector.MissedSignalReport report = run.analyze();
            assertEquals(1, report.abandonedDrains.size(), "two timers of one pass are no cycle: " + report);
            assertEquals(List.of(), report.reArmingDrains, report.toString());
        } finally {
            scheduler.shutdownNow();
        }
    }

    /**
     * A back-off drain whose passes also set a long timer of the drain's class is still re-arming
     * (#2148 re-review): the timer, scheduled after the re-arm, must not move the point the next
     * pass is counted from out to its own half-way mark.
     */
    @Test
    void aBackOffDrainThatAlsoSetsALongTimerOfItsClassIsReArming() throws InterruptedException {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        try {
            MissedSignalDetector run = new MissedSignalDetector(Duration.ZERO, Duration.ofMillis(200));
            AtomicInteger counter = new AtomicInteger();
            AtomicInteger passes = new AtomicInteger();
            CountDownLatch backedOff = new CountDownLatch(6);
            Runnable[] drain = new Runnable[1];
            drain[0] = () -> {
                if (passes.incrementAndGet() == 1) {
                    add(counter, -1, null);              // takes 1 of 3, then backs off for good
                } else {
                    backedOff.countDown();
                }
                AgentConcurrencyUtilHooks.schedule(scheduler, () -> drain[0].run(), 20, TimeUnit.MILLISECONDS);
                AgentConcurrencyUtilHooks.schedule(scheduler, () -> { }, 30, TimeUnit.SECONDS); // a timeout
            };
            add(counter, 1, run);
            AgentConcurrencyUtilHooks.execute(scheduler, drain[0]);
            run.agentWatch(counter);
            add(counter, 1, run);
            add(counter, 1, run);
            assertTrue(backedOff.await(10, TimeUnit.SECONDS), "the drain never backed off");
            Thread.sleep(250);                           // past the 200 ms limit, still backing off
            MissedSignalDetector.MissedSignalReport report = run.analyze();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (report.reArmingDrains.isEmpty() && System.nanoTime() - deadline < 0) {
                Thread.sleep(7);                         // a look inside a pass excuses the drain
                report = run.analyze();
            }
            assertEquals(List.of(), report.abandonedDrains, "it keeps coming back, so it was not abandoned: " + report);
            assertEquals(1, report.reArmingDrains.size(), report.toString());
            java.util.regex.Matcher times = java.util.regex.Pattern.compile("passes (\\d+) times")
                    .matcher(report.reArmingDrains.get(0));
            assertTrue(times.find(), report.reArmingDrains.get(0));
            assertTrue(Integer.parseInt(times.group(1)) >= 5,
                    "each of its passes is one re-arm, whatever order it schedules the timeout in: "
                            + report.reArmingDrains.get(0));
        } finally {
            scheduler.shutdownNow();
        }
    }

    /**
     * Two tasks of the drain's class scheduled a nanosecond out by one pass past the limit are no
     * re-arm (#2148 re-review): a delay that short has no half-way mark to tell a second pass from a
     * second schedule of the same pass, so the drain that then never comes back stays abandoned.
     */
    @Test
    void nanosecondSchedulesOfOnePassAreNoReArm() throws InterruptedException {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        try {
            MissedSignalDetector run = new MissedSignalDetector(Duration.ZERO, Duration.ofMillis(200));
            AtomicInteger counter = new AtomicInteger();
            AtomicInteger passes = new AtomicInteger();
            CountDownLatch done = new CountDownLatch(1);
            Runnable[] drain = new Runnable[1];
            drain[0] = () -> {
                if (passes.incrementAndGet() == 1) {
                    add(counter, -1, null);              // takes 1 of 3, comes back once past the limit
                    AgentConcurrencyUtilHooks.schedule(scheduler, () -> drain[0].run(), 300, TimeUnit.MILLISECONDS);
                } else {
                    AgentConcurrencyUtilHooks.schedule(scheduler, () -> { }, 1, TimeUnit.NANOSECONDS);
                    AgentConcurrencyUtilHooks.schedule(scheduler, () -> { }, 1, TimeUnit.NANOSECONDS);
                    done.countDown();                    // and never again
                }
            };
            add(counter, 1, run);
            AgentConcurrencyUtilHooks.execute(scheduler, drain[0]);
            run.agentWatch(counter);
            add(counter, 1, run);
            add(counter, 1, run);
            assertTrue(done.await(10, TimeUnit.SECONDS), "the second pass never ran");
            Thread.sleep(50);
            settled(scheduler);
            MissedSignalDetector.MissedSignalReport report = run.analyze();
            assertEquals(1, report.abandonedDrains.size(), "one delayed re-arm and two nanosecond tasks: " + report);
            assertEquals(List.of(), report.reArmingDrains, report.toString());
        } finally {
            scheduler.shutdownNow();
        }
    }

    /** A pass started by an immediate schedule knows its gate too, the #2105 shape (#2148 review). */
    @Test
    void aPassStartedByAnImmediateScheduleDefersItsGate() throws InterruptedException {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        try {
            MissedSignalDetector run = run();
            AtomicInteger counter = new AtomicInteger();
            CountDownLatch backedOff = new CountDownLatch(1);
            Runnable drain = backingOffDrain(scheduler, counter, new AtomicInteger(), backedOff, new AtomicReference<>());
            add(counter, 1, run);
            AgentConcurrencyUtilHooks.schedule(scheduler, drain, 0, TimeUnit.MILLISECONDS);
            run.agentWatch(counter);
            add(counter, 1, run);
            add(counter, 1, run);
            assertTrue(backedOff.await(10, TimeUnit.SECONDS), "pass 2 never ran");
            Thread.sleep(100);
            assertEquals(List.of(), findings(run), "pass 2 re-armed the drain for an hour before taking anything");
        } finally {
            scheduler.shutdownNow();
        }
    }

    /**
     * A pass started by either Runnable submit knows its gate, as one started by execute does
     * (#2148 review): it takes, ends its take window with a timeout of another class, and re-arms,
     * which only the gate its submit handed it matches.
     */
    @Test
    void aPassStartedBySubmitDefersItsGate() throws InterruptedException {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        try {
            MissedSignalDetector run = run();
            AtomicInteger counter = new AtomicInteger();
            AtomicInteger resulted = new AtomicInteger();
            CountDownLatch passed = new CountDownLatch(2);
            Runnable drain = takeThenTimeoutThenReArm(scheduler, counter, passed);
            Runnable other = takeThenTimeoutThenReArm(scheduler, resulted, passed);
            add(counter, 1, run);
            AgentConcurrencyUtilHooks.submit(scheduler, drain);
            add(resulted, 1, run);
            AgentConcurrencyUtilHooks.submit(scheduler, other, "r");
            run.agentWatch(counter);
            run.agentWatch(resulted);
            add(counter, 2, run);
            add(resulted, 2, run);
            assertTrue(passed.await(10, TimeUnit.SECONDS), "a pass never ran");
            settled(scheduler);
            assertEquals(List.of(), findings(run), "both passes re-armed their drains");
        } finally {
            scheduler.shutdownNow();
        }
    }

    /** A drain whose pass takes one, schedules a timeout of another class, then re-arms for an hour. */
    static Runnable takeThenTimeoutThenReArm(ScheduledExecutorService scheduler, AtomicInteger counter,
            CountDownLatch passed) {
        Runnable[] drain = new Runnable[1];
        drain[0] = () -> {
            add(counter, -1, null);
            AgentConcurrencyUtilHooks.schedule(scheduler, Timeouts.timeout(), 1, TimeUnit.HOURS);
            AgentConcurrencyUtilHooks.schedule(scheduler, () -> drain[0].run(), 1, TimeUnit.HOURS);
            passed.countDown();
        };
        return drain[0];
    }

    /**
     * A timer that hands the drain to a worker pool, schedule(() -> pool.execute(drain)): the
     * worker's pass, started with no add from 0, keeps the gate the timer's pass carried (#2148 review).
     */
    @Test
    void aDrainHandedOnThroughATimerKeepsItsGate() throws InterruptedException {
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);
        ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(1);
        try {
            MissedSignalDetector run = run();
            AtomicInteger counter = new AtomicInteger();
            AtomicInteger passes = new AtomicInteger();
            CountDownLatch backedOff = new CountDownLatch(1);
            Runnable[] drain = new Runnable[1];
            drain[0] = () -> {
                Runnable trampoline = () -> AgentConcurrencyUtilHooks.execute(pool, () -> drain[0].run());
                if (passes.incrementAndGet() == 1) {
                    add(counter, -1, null);
                    AgentConcurrencyUtilHooks.schedule(timer, trampoline, 50, TimeUnit.MILLISECONDS);
                } else {                                 // backs off before taking, through the timer again
                    AgentConcurrencyUtilHooks.schedule(timer, trampoline, 1, TimeUnit.HOURS);
                    backedOff.countDown();
                }
            };
            add(counter, 1, run);
            AgentConcurrencyUtilHooks.execute(pool, () -> drain[0].run());
            run.agentWatch(counter);
            add(counter, 1, run);
            add(counter, 1, run);
            assertTrue(backedOff.await(10, TimeUnit.SECONDS), "pass 2 never ran");
            Thread.sleep(100);
            settled(pool);
            settled(timer);
            assertEquals(List.of(), findings(run), "the worker's pass 2 re-armed the drain through the timer");
        } finally {
            timer.shutdownNow();
            pool.shutdownNow();
        }
    }

    /**
     * A ReArm restores the thread's pass when it ends, and the pass's take window ends with it
     * (#2148 review): a later task of the same class
     * the scheduler's thread runs outside any pass, scheduling a delayed task of that class, defers
     * nothing, and the drain that took once and was abandoned is reported.
     */
    @Test
    void aReArmedPassEndsWithItsTask() throws InterruptedException {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        try {
            MissedSignalDetector run = run();
            AtomicInteger counter = new AtomicInteger();
            CountDownLatch passed = new CountDownLatch(1);
            Runnable drain = () -> {
                add(counter, -1, null);                  // takes 1 of 3 and never comes back
                passed.countDown();                      // its take window ends with the pass
            };
            add(counter, 1, run);
            AgentConcurrencyUtilHooks.schedule(scheduler, drain, 0, TimeUnit.MILLISECONDS);
            run.agentWatch(counter);
            add(counter, 1, run);
            add(counter, 1, run);
            assertTrue(passed.await(10, TimeUnit.SECONDS), "the pass never ran");
            CountDownLatch later = new CountDownLatch(1);
            scheduler.execute(() -> {                    // not woven: no pass of its own
                AgentConcurrencyUtilHooks.schedule(scheduler, () -> { }, 1, TimeUnit.HOURS);
                later.countDown();
            });
            assertTrue(later.await(10, TimeUnit.SECONDS), "the later task never ran");
            settled(scheduler);
            List<String> found = findings(run);
            assertEquals(1, found.size(), "the pass ended with its task; nothing re-armed the drain: " + found);
        } finally {
            scheduler.shutdownNow();
        }
    }

    /**
     * A pass started by execute ends its take window with it, as a ReArm pass does (#2148 review 4):
     * a later task of the same class on that pool thread, outside any pass, defers nothing.
     */
    @Test
    void anExecutedPassEndsItsTakeWindowWithIt() throws InterruptedException {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        try {
            MissedSignalDetector run = run();
            AtomicInteger counter = new AtomicInteger();
            CountDownLatch passed = new CountDownLatch(1);
            Runnable drain = () -> {
                add(counter, -1, null);                  // takes 1 of 3 and never comes back
                passed.countDown();
            };
            add(counter, 1, run);
            AgentConcurrencyUtilHooks.execute(scheduler, drain);
            run.agentWatch(counter);
            add(counter, 1, run);
            add(counter, 1, run);
            assertTrue(passed.await(10, TimeUnit.SECONDS), "the pass never ran");
            CountDownLatch later = new CountDownLatch(1);
            scheduler.execute(() -> {                    // not woven: no pass of its own
                AgentConcurrencyUtilHooks.schedule(scheduler, () -> { }, 1, TimeUnit.HOURS);
                later.countDown();
            });
            assertTrue(later.await(10, TimeUnit.SECONDS), "the later task never ran");
            settled(scheduler);
            List<String> found = findings(run);
            assertEquals(1, found.size(), "the pass's take window ended with it: " + found);
        } finally {
            scheduler.shutdownNow();
        }
    }

    /**
     * A pass that runs another pass of its gate inline (a pool worker helping in awaitQuiescence)
     * keeps its own take window when the inner pass ends (#2148 review 4): its re-arm after a take
     * still defers the gate for the whole delay. The run's pass limit is zero, so only the take
     * window can keep it silent.
     */
    @Test
    void aNestedInlinePassLeavesTheOuterTakeWindow() throws InterruptedException {
        java.util.concurrent.ForkJoinPool pool = new java.util.concurrent.ForkJoinPool(1);
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);
        try {
            MissedSignalDetector run = new MissedSignalDetector(Duration.ZERO, Duration.ZERO);
            AtomicInteger counter = new AtomicInteger();
            CountDownLatch handled = new CountDownLatch(1);
            CountDownLatch passed = new CountDownLatch(1);
            Runnable[] drain = new Runnable[1];
            java.util.concurrent.atomic.AtomicBoolean ranInline = new java.util.concurrent.atomic.AtomicBoolean();
            drain[0] = () -> {
                add(counter, -1, null);                  // the take opens this pass's window
                AgentConcurrencyUtilHooks.execute(pool, handled::countDown);
                pool.awaitQuiescence(5, TimeUnit.SECONDS); // runs that item pass inline, here
                ranInline.set(handled.getCount() == 0);
                AgentConcurrencyUtilHooks.schedule(timer, () -> drain[0].run(), 1, TimeUnit.HOURS);
                passed.countDown();
            };
            add(counter, 1, run);
            AgentConcurrencyUtilHooks.execute(pool, drain[0]);
            run.agentWatch(counter);
            add(counter, 1, run);
            add(counter, 1, run);
            assertTrue(passed.await(10, TimeUnit.SECONDS), "the pass never ran");
            assertTrue(ranInline.get(), "the item pass ran inline, before the re-arm");
            assertTrue(pool.awaitQuiescence(10, TimeUnit.SECONDS));
            assertEquals(List.of(), findings(run), "the re-arm after the take still deferred the gate");
        } finally {
            pool.shutdownNow();
            timer.shutdownNow();
        }
    }

    /**
     * An inner pass of the same gate that takes, run inline in an outer pass that took nothing,
     * leaves its take for the outer pass (#2148 review 5): the outer re-arm defers the gate for its
     * whole delay. The run's pass limit is zero, so only the take window can keep it silent.
     */
    @Test
    void anInnerPassOfTheSameGateLeavesItsTakeForTheOuterPass() throws InterruptedException {
        java.util.concurrent.ForkJoinPool pool = new java.util.concurrent.ForkJoinPool(1);
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);
        try {
            MissedSignalDetector run = new MissedSignalDetector(Duration.ZERO, Duration.ZERO);
            AtomicInteger counter = new AtomicInteger();
            AtomicInteger passes = new AtomicInteger();
            CountDownLatch passed = new CountDownLatch(1);
            java.util.concurrent.atomic.AtomicBoolean ranInline = new java.util.concurrent.atomic.AtomicBoolean();
            Runnable[] drain = new Runnable[1];
            drain[0] = () -> {
                if (passes.incrementAndGet() == 1) {     // the outer pass takes nothing itself
                    AgentConcurrencyUtilHooks.execute(pool, () -> drain[0].run());
                    pool.awaitQuiescence(5, TimeUnit.SECONDS); // the inner pass runs here and takes
                    ranInline.set(passes.get() == 2);
                    AgentConcurrencyUtilHooks.schedule(timer, () -> drain[0].run(), 1, TimeUnit.HOURS);
                    passed.countDown();
                } else {
                    add(counter, -1, null);
                }
            };
            add(counter, 1, run);
            AgentConcurrencyUtilHooks.execute(pool, drain[0]);
            run.agentWatch(counter);
            add(counter, 1, run);
            add(counter, 1, run);
            assertTrue(passed.await(10, TimeUnit.SECONDS), "the outer pass never ran");
            assertTrue(ranInline.get(), "the inner pass ran inline, before the re-arm");
            assertTrue(pool.awaitQuiescence(10, TimeUnit.SECONDS));
            assertEquals(List.of(), findings(run), "the inner pass's take is the outer drain's progress");
        } finally {
            pool.shutdownNow();
            timer.shutdownNow();
        }
    }

    /**
     * A take outside any pass leaves a window on the pool thread; a top-level pass ends it rather
     * than putting it back (#2148 review 5), so a heartbeat of the drain's class the pass starts,
     * whose last beat re-schedules it for an hour, does not defer an abandoned drain through it. The
     * run's pass limit is zero, so only a take window could keep it silent.
     */
    @Test
    void aTopLevelPassDoesNotPutBackAnEarlierTasksWindow() throws InterruptedException {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        try {
            MissedSignalDetector run = new MissedSignalDetector(Duration.ZERO, Duration.ZERO);
            AtomicInteger counter = new AtomicInteger();
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch beaten = new CountDownLatch(3);
            scheduler.execute(() -> {                    // not woven: a take outside any pass
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                add(counter, -1, null);
            });
            AtomicInteger beats = new AtomicInteger();
            Runnable[] beat = new Runnable[1];
            beat[0] = () -> {
                beaten.countDown();
                long delay = beats.incrementAndGet() < 3 ? 10 : TimeUnit.HOURS.toMillis(1);
                AgentConcurrencyUtilHooks.schedule(scheduler, () -> beat[0].run(), delay, TimeUnit.MILLISECONDS);
            };
            Runnable drain = () -> {
                add(counter, -1, null);
                AgentConcurrencyUtilHooks.schedule(scheduler, beat[0], 10, TimeUnit.MILLISECONDS);
            };
            add(counter, 2, run);                        // from 0: the execute below is gated
            AgentConcurrencyUtilHooks.execute(scheduler, drain);
            run.agentWatch(counter);
            add(counter, 1, run);
            release.countDown();
            assertTrue(beaten.await(10, TimeUnit.SECONDS), "the heartbeat never beat three times");
            Thread.sleep(100);
            settled(scheduler);
            MissedSignalDetector.MissedSignalReport report = run.analyze();
            assertEquals(List.of(), report.abandonedDrains, "a heartbeat of the drain's class kept re-arming");
            assertEquals(1, report.reArmingDrains.size(),
                    "no earlier window deferred the abandoned drain, which is reported beside its heartbeat (#2148): "
                            + report);
        } finally {
            scheduler.shutdownNow();
        }
    }

    /**
     * An inner pass of another gate, run inline in an outer pass that took, puts the outer pass's
     * window back when it ends (#2148 review 6): the outer re-arm still defers its own gate for the
     * whole delay. The inner drain is a Drain object, a class the outer gate does not declare, so it
     * carries its own gate; the run's pass limit is zero, so only the take window keeps it silent.
     */
    @Test
    void anInnerPassOfAnotherGatePutsTheOuterWindowBack() throws InterruptedException {
        java.util.concurrent.ForkJoinPool pool = new java.util.concurrent.ForkJoinPool(1);
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);
        try {
            MissedSignalDetector run = new MissedSignalDetector(Duration.ZERO, Duration.ZERO);
            Drain inner = produce(new AtomicInteger(), 1, 1, run); // its own gate, drained to 0 inline
            AtomicInteger counter = new AtomicInteger();
            CountDownLatch passed = new CountDownLatch(1);
            java.util.concurrent.atomic.AtomicBoolean ranInline = new java.util.concurrent.atomic.AtomicBoolean();
            Runnable[] drain = new Runnable[1];
            drain[0] = () -> {
                add(counter, -1, null);                  // the take opens this pass's window
                AgentConcurrencyUtilHooks.execute(pool, inner);
                pool.awaitQuiescence(5, TimeUnit.SECONDS); // the inner pass runs here and takes from its gate
                ranInline.set(inner.took.getCount() == 0);
                AgentConcurrencyUtilHooks.schedule(timer, () -> drain[0].run(), 1, TimeUnit.HOURS);
                passed.countDown();
            };
            add(counter, 1, run);
            AgentConcurrencyUtilHooks.execute(pool, drain[0]);
            run.agentWatch(counter);
            add(counter, 1, run);
            add(counter, 1, run);
            assertTrue(passed.await(10, TimeUnit.SECONDS), "the outer pass never ran");
            assertTrue(ranInline.get(), "the inner pass ran inline, before the re-arm");
            assertTrue(pool.awaitQuiescence(10, TimeUnit.SECONDS));
            assertEquals(List.of(), findings(run), "the outer pass's take window came back after the inner pass");
        } finally {
            pool.shutdownNow();
            timer.shutdownNow();
        }
    }

    /**
     * A take outside any pass, made between a drain's pass and a re-armed beat of it, is no re-arm
     * window inside that beat (#2148 review 6): the beat, taking nothing and re-scheduling itself
     * for an hour, does not defer the abandoned drain through it. Pass limit zero, as above.
     */
    @Test
    void aTopLevelPassStartsWithNoWindow() throws InterruptedException {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        try {
            MissedSignalDetector run = new MissedSignalDetector(Duration.ZERO, Duration.ZERO);
            AtomicInteger counter = new AtomicInteger();
            CountDownLatch beaten = new CountDownLatch(1);
            Runnable[] beat = new Runnable[1];
            beat[0] = () -> {
                AgentConcurrencyUtilHooks.schedule(scheduler, () -> beat[0].run(), 1, TimeUnit.HOURS);
                beaten.countDown();
            };
            Runnable drain = () -> {
                add(counter, -1, null);
                AgentConcurrencyUtilHooks.schedule(scheduler, beat[0], 20, TimeUnit.MILLISECONDS);
            };
            add(counter, 1, run);
            AgentConcurrencyUtilHooks.execute(scheduler, drain);
            run.agentWatch(counter);
            add(counter, 2, run);
            scheduler.execute(() -> add(counter, -1, null)); // not woven: a take outside any pass
            assertTrue(beaten.await(10, TimeUnit.SECONDS), "the beat never ran");
            settled(scheduler);
            List<String> found = findings(run);
            assertEquals(1, found.size(), "the earlier task's window did not defer the drain: " + found);
        } finally {
            scheduler.shutdownNow();
        }
    }

    /** Each woven swap, update or store of an {@code AtomicInteger}, moving it from {@code from} to {@code to}. */
    @SuppressWarnings("deprecation") // weakCompareAndSet is one of the forms woven
    static Map<String, java.util.function.BiConsumer<AtomicInteger, int[]>> swaps() {
        Map<String, java.util.function.BiConsumer<AtomicInteger, int[]>> forms = new LinkedHashMap<>();
        forms.put("compareAndSet", (c, v) -> TelemetryRegistry.compareAndSetAtomicInteger(c, v[0], v[1]));
        forms.put("weakCompareAndSet", (c, v) -> TelemetryRegistry.weakCompareAndSetAtomicInteger(c, v[0], v[1]));
        forms.put("weakCompareAndSetPlain", (c, v) -> TelemetryRegistry.weakCompareAndSetPlainAtomicInteger(c, v[0], v[1]));
        forms.put("weakCompareAndSetVolatile", (c, v) -> TelemetryRegistry.weakCompareAndSetVolatileAtomicInteger(c, v[0], v[1]));
        forms.put("weakCompareAndSetAcquire", (c, v) -> TelemetryRegistry.weakCompareAndSetAcquireAtomicInteger(c, v[0], v[1]));
        forms.put("weakCompareAndSetRelease", (c, v) -> TelemetryRegistry.weakCompareAndSetReleaseAtomicInteger(c, v[0], v[1]));
        forms.put("compareAndExchange", (c, v) -> TelemetryRegistry.compareAndExchangeAtomicInteger(c, v[0], v[1]));
        forms.put("compareAndExchangeAcquire", (c, v) -> TelemetryRegistry.compareAndExchangeAcquireAtomicInteger(c, v[0], v[1]));
        forms.put("compareAndExchangeRelease", (c, v) -> TelemetryRegistry.compareAndExchangeReleaseAtomicInteger(c, v[0], v[1]));
        forms.put("getAndSet", (c, v) -> TelemetryRegistry.getAndSetAtomicInteger(c, v[1]));
        forms.put("getAndUpdate", (c, v) -> TelemetryRegistry.getAndUpdateAtomicInteger(c, x -> v[1]));
        forms.put("updateAndGet", (c, v) -> TelemetryRegistry.updateAndGetAtomicInteger(c, x -> v[1]));
        forms.put("getAndAccumulate", (c, v) -> TelemetryRegistry.getAndAccumulateAtomicInteger(c, v[1], (x, y) -> y));
        forms.put("accumulateAndGet", (c, v) -> TelemetryRegistry.accumulateAndGetAtomicInteger(c, v[1], (x, y) -> y));
        // The stores, which return no previous value: the hook reads it just before (#2105).
        forms.put("set", (c, v) -> TelemetryRegistry.setAtomicInteger(c, v[1]));
        forms.put("lazySet", (c, v) -> TelemetryRegistry.lazySetAtomicInteger(c, v[1]));
        forms.put("setPlain", (c, v) -> TelemetryRegistry.setPlainAtomicInteger(c, v[1]));
        forms.put("setOpaque", (c, v) -> TelemetryRegistry.setOpaqueAtomicInteger(c, v[1]));
        forms.put("setRelease", (c, v) -> TelemetryRegistry.setReleaseAtomicInteger(c, v[1]));
        forms.put("setUnrelated", (c, v) -> TelemetryRegistry.setAtomicIntegerUnrelated(c, v[1]));
        forms.put("lazySetUnrelated", (c, v) -> TelemetryRegistry.lazySetAtomicIntegerUnrelated(c, v[1]));
        forms.put("setPlainUnrelated", (c, v) -> TelemetryRegistry.setPlainAtomicIntegerUnrelated(c, v[1]));
        forms.put("setOpaqueUnrelated", (c, v) -> TelemetryRegistry.setOpaqueAtomicIntegerUnrelated(c, v[1]));
        forms.put("setReleaseUnrelated", (c, v) -> TelemetryRegistry.setReleaseAtomicIntegerUnrelated(c, v[1]));
        return forms;
    }

    /**
     * A swap or update opens no gate (#2105 review): swaps are how a state machine, a flag, a
     * spin lock or a one-shot guard moves, and none of them owes a drain. Each form moves a fresh
     * counter from 0 to 1 and the schedule after it gates nothing.
     */
    @Test
    void aSwapOrUpdateFromZeroOpensNoGate() {
        run();
        MissedSignalDetector.agentScheduleAnswered(); // no add left over from another test on this thread
        Map<String, Object> gated = new LinkedHashMap<>();
        swaps().forEach((name, swap) -> {
            AtomicInteger counter = new AtomicInteger();
            KEPT.add(counter);
            while (counter.get() == 0) {
                swap.accept(counter, new int[] {0, 1});
            }
            Object opened = MissedSignalDetector.agentTaskScheduled(LOOP, new Drain(counter, 1, new CountDownLatch(0)));
            if (opened != null) {
                gated.put(name, opened);
            }
        });
        assertEquals(Map.of(), gated, "a swap from 0 opened a gate");
    }

    /**
     * A swap remembers nothing for the schedule after it (#2105 review): an add from 0 on one
     * counter, then a swap of another counter, then the schedule, still gates the first.
     */
    @Test
    void aSwapBetweenTheAddAndTheScheduleKeepsTheAdd() {
        run(); // follows drains, whichever test ran before
        AtomicInteger wip = new AtomicInteger();
        AtomicInteger epoch = new AtomicInteger(5);
        KEPT.add(wip);
        KEPT.add(epoch);
        add(wip, 1, null);
        assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(epoch, 5, 6));
        assertEquals(wip, MissedSignalDetector.agentTaskScheduled(LOOP, new Drain(wip, 1, new CountDownLatch(0))),
                "the swap of another counter took the add's place");
    }

    /** The drain of the swap tests: it applies one swap form to its counter, inside its own run. */
    static final class SwappingDrain implements Runnable {
        private final AtomicInteger counter;
        private final java.util.function.BiConsumer<AtomicInteger, int[]> swap;
        private final int from;
        private final int to;

        SwappingDrain(AtomicInteger counter, java.util.function.BiConsumer<AtomicInteger, int[]> swap, int from, int to) {
            this.counter = counter;
            this.swap = swap;
            this.from = from;
            this.to = to;
        }

        @Override
        public void run() {
            swap.accept(counter, new int[] {from, to});
        }
    }

    /**
     * On a counter an add form gates, every swap or update form that lowers it is the drain taking
     * work off (#2105): three adds, then a swap from 3 to 2 inside the drain, leaves two counted
     * and is reported; before #2105 the gate was never taken from and stayed unjudged.
     */
    @Test
    void aSwapOnAGatedCounterIsATake() throws InterruptedException {
        Map<String, Integer> missed = new LinkedHashMap<>();
        for (Map.Entry<String, java.util.function.BiConsumer<AtomicInteger, int[]>> form : swaps().entrySet()) {
            MissedSignalDetector run = run();
            AtomicInteger counter = new AtomicInteger();
            SwappingDrain drain = new SwappingDrain(counter, form.getValue(), 3, 2);
            add(counter, 1, run);
            schedule(drain, run);
            add(counter, 1, run);
            add(counter, 1, run);
            for (int i = 0; i < 100 && counter.get() == 3; i++) { // a weak swap may fail spuriously
                onAnotherThread(drain);
            }
            int found = findings(run).size();
            if (found != 1) {
                missed.put(form.getKey(), found);
            }
        }
        assertEquals(Map.of(), missed, "these forms took one of three inside the drain and were not reported once");
    }

    /**
     * A swap that failed, or stored the value it found, moved nothing (#2105): a failed attempt to
     * lower a gated counter, made inside the drain, is no take, so the gate stays unjudged.
     */
    @Test
    void aFailedOrUnchangedSwapIsNoTake() throws InterruptedException {
        Map<String, Integer> reported = new LinkedHashMap<>();
        for (Map.Entry<String, java.util.function.BiConsumer<AtomicInteger, int[]>> form : swaps().entrySet()) {
            boolean update = !form.getKey().contains("ompareAnd");
            MissedSignalDetector run = run();
            AtomicInteger counter = new AtomicInteger();
            // An update or a store always lands, so it stores the value it found; a swap expects 5 of a 3.
            SwappingDrain drain = new SwappingDrain(counter, form.getValue(), update ? 3 : 5, update ? 3 : 4);
            add(counter, 1, run);
            schedule(drain, run);
            add(counter, 2, run);
            onAnotherThread(drain);
            assertEquals(3, counter.get(), form.getKey());
            if (!findings(run).isEmpty()) {
                reported.put(form.getKey(), findings(run).size());
            }
        }
        assertEquals(Map.of(), reported, "a swap that moved nothing was read as a take");
    }

    /**
     * A swap to a sentinel keeps its direction (#2105 review): getAndSet(Integer.MIN_VALUE) from 1
     * is a take, not an add of Integer.MAX_VALUE, and leaves what it stored. Once the counter is put
     * back to 2 behind the hooks' back, the gate that was taken from is judged and reported.
     */
    @Test
    void aSwapToASentinelIsATake() throws InterruptedException {
        MissedSignalDetector run = run();
        AtomicInteger counter = new AtomicInteger();
        SwappingDrain drain = new SwappingDrain(counter, swaps().get("getAndSet"), 0, Integer.MIN_VALUE);
        add(counter, 1, run);
        schedule(drain, run);
        onAnotherThread(drain);
        counter.set(2); // not woven: a value only the analysis reads
        List<String> found = findings(run);
        assertEquals(1, found.size(), "the swap to MIN_VALUE was not read as a take: " + found);
        assertTrue(found.get(0).contains("the last take from it left " + Integer.MIN_VALUE), found.get(0));
    }

    /**
     * A swap that raises a gated counter is an add (#2105 review): one from 0 opens the gate again
     * and one above 0 counts toward the adds since the last take, which the finding reports, and
     * the swapping thread is told to have its run watch the gate. A drain that took everything, then
     * a compareAndSet from 0 to 1 and one from 1 to 2, reports two adds since the take.
     */
    @Test
    void aRaiseBySwapOnAGateCountsAsAnAdd() throws InterruptedException {
        MissedSignalDetector run = run();
        AtomicInteger counter = new AtomicInteger();
        SwappingDrain drain = new SwappingDrain(counter, swaps().get("getAndSet"), 0, 0);
        add(counter, 1, run);
        schedule(drain, run);
        onAnotherThread(drain);
        assertEquals(0, counter.get());
        assertTrue(counter.compareAndSet(0, 1));
        assertTrue(MissedSignalDetector.agentCounterSwapped(counter, 0, 1), "a raise from 0 on a gate is to be watched");
        assertTrue(counter.compareAndSet(1, 2));
        assertTrue(MissedSignalDetector.agentCounterSwapped(counter, 1, 2), "a raise on a gate is to be watched");
        List<String> found = findings(run);
        assertEquals(1, found.size(), found.toString());
        assertTrue(found.get(0).contains("the 2 adds since"), found.get(0));
    }

    /**
     * A state machine moved by swaps opens no gate (#2105 review): NEW 0, SCHEDULED 1, RUNNING 2,
     * DONE 3, with a retry from RUNNING back to SCHEDULED inside the job, rests at DONE and is
     * never reported; so does a pause and resume (STOPPED 0, RUNNING 1, PAUSED 2) that rests at
     * RUNNING after the job's pass.
     */
    @Test
    void aStateMachineMovedBySwapsIsNeverReported() throws InterruptedException {
        MissedSignalDetector run = run();
        MissedSignalDetector.agentScheduleAnswered(); // no add left over from another test on this thread
        AtomicInteger state = new AtomicInteger();
        KEPT.add(state);
        Runnable job = () -> {
            TelemetryRegistry.compareAndSetAtomicInteger(state, 1, 2);
            TelemetryRegistry.compareAndSetAtomicInteger(state, 2, 1); // a retry
            TelemetryRegistry.compareAndSetAtomicInteger(state, 1, 2);
            TelemetryRegistry.compareAndSetAtomicInteger(state, 2, 3);
        };
        assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(state, 0, 1));
        schedule(job, run);
        run.agentWatch(state);
        onAnotherThread(job);
        AtomicInteger paused = new AtomicInteger();
        KEPT.add(paused);
        Runnable resume = () -> TelemetryRegistry.compareAndSetAtomicInteger(paused, 2, 1);
        assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(paused, 0, 1));
        schedule(resume, run);
        run.agentWatch(paused);
        assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(paused, 1, 2));
        onAnotherThread(resume);
        assertEquals(List.of(), findings(run));
        assertFalse(MissedSignalDetector.gates(state) || MissedSignalDetector.gates(paused), "a swap opened a gate");
    }

    /**
     * A flag a compareAndSet raises from 0 to 1 before it schedules the task (the actor-mailbox
     * shape, or a one-shot guard) opens no gate (#2105 review), so a fresh guard per task never
     * evicts a real drain's gate.
     */
    @Test
    void aFlagRaisedBySwapIsNoGate() {
        run();
        MissedSignalDetector.agentScheduleAnswered(); // no add left over from another test on this thread
        for (int i = 0; i < 3; i++) {
            AtomicInteger scheduled = new AtomicInteger();
            KEPT.add(scheduled);
            assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(scheduled, 0, 1));
            assertNull(MissedSignalDetector.agentTaskScheduled(LOOP, () -> { }), "guard " + i + " opened a gate");
        }
    }

    /**
     * A drain whose work-in-progress counter is an {@code int} field moved by an
     * {@code AtomicIntegerFieldUpdater}, as Reactor's operators keep {@code WIP}: it takes
     * {@code take} through the woven {@code addAndGet}, a {@code compareAndSet} or
     * {@code weakCompareAndSet} loop, {@code getAndSet}, {@code updateAndGet}, {@code set} or
     * {@code lazySet} on {@code wip}, or, to show the two fields apart, from {@code other}.
     */
    static final class WipDrain implements Runnable {
        enum Take { ADD, SWAP, WEAK, SET, UPDATE, OTHER, STORE, LAZY, WRITE }

        /** The name the weaver gives {@code wip}, as {@code declaringClass.field}. */
        static final String WIP_FIELD = WipDrain.class.getName() + ".wip";
        static final java.util.concurrent.atomic.AtomicIntegerFieldUpdater<WipDrain> WIP =
                java.util.concurrent.atomic.AtomicIntegerFieldUpdater.newUpdater(WipDrain.class, "wip");
        /** A second updater on {@code wip}, as a second copy of a class, or a second binding, makes. */
        static final java.util.concurrent.atomic.AtomicIntegerFieldUpdater<WipDrain> WIP_AGAIN =
                java.util.concurrent.atomic.AtomicIntegerFieldUpdater.newUpdater(WipDrain.class, "wip");
        static final java.util.concurrent.atomic.AtomicIntegerFieldUpdater<WipDrain> OTHER =
                java.util.concurrent.atomic.AtomicIntegerFieldUpdater.newUpdater(WipDrain.class, "other");

        static {
            // what the weaver emits after each newUpdater, so the updater's field resolves without the agent
            TelemetryRegistry.atomicUpdaterBound(WIP, WIP_FIELD);
            TelemetryRegistry.atomicUpdaterBound(WIP_AGAIN, WIP_FIELD);
        }
        volatile int wip;
        volatile int other;
        private final int take;
        private final Take via;

        WipDrain(int take, Take via) {
            this.take = take;
            this.via = via;
        }

        @Override
        public void run() {
            switch (via) {
                case ADD -> TelemetryRegistry.addAndGetIntUpdater(WIP, this, -take);
                case OTHER -> TelemetryRegistry.addAndGetIntUpdater(OTHER, this, -take);
                case UPDATE -> TelemetryRegistry.updateAndGetIntUpdater(WIP, this, v -> v - take);
                case SWAP -> {
                    int seen;
                    do {
                        seen = WIP.get(this);
                    } while (!TelemetryRegistry.compareAndSetIntUpdater(WIP, this, seen, seen - take));
                }
                case WEAK -> {
                    int seen;
                    do {
                        seen = WIP.get(this);
                    } while (!TelemetryRegistry.weakCompareAndSetIntUpdater(WIP, this, seen, seen - take));
                }
                case SET -> TelemetryRegistry.getAndSetIntUpdater(WIP, this, WIP.get(this) - take); // one thread takes
                case STORE -> TelemetryRegistry.setIntUpdater(WIP, this, WIP.get(this) - take);
                case LAZY -> TelemetryRegistry.lazySetIntUpdater(WIP, this, WIP.get(this) - take);
                case WRITE -> { // a direct write to the field, as the weaver hooks every volatile store
                    int left = wip - take;
                    TelemetryRegistry.volatileStore(this, left, WIP_FIELD);
                    wip = left;
                }
            }
        }
    }

    /**
     * A counter kept in an {@code int} field and moved by an {@code AtomicIntegerFieldUpdater} gates
     * its drain like an {@code AtomicInteger} (#2105): three adds, the first from 0 through
     * getAndIncrement and scheduling the drain, then a take of one is reported, a take of all three
     * is not, whether the drain takes through addAndGet, a compareAndSet or weakCompareAndSet loop,
     * getAndSet, updateAndGet, set, lazySet, or a direct write to the field.
     */
    @Test
    void aFieldUpdaterCounterGatesItsDrain() throws InterruptedException {
        Map<String, String> wrong = new LinkedHashMap<>();
        for (WipDrain.Take via : List.of(WipDrain.Take.ADD, WipDrain.Take.SWAP, WipDrain.Take.WEAK, WipDrain.Take.SET,
                WipDrain.Take.UPDATE, WipDrain.Take.STORE, WipDrain.Take.LAZY, WipDrain.Take.WRITE)) {
            for (int take : new int[] {1, 3}) {
                MissedSignalDetector run = run();
                WipDrain drain = new WipDrain(take, via);
                KEPT.add(drain);
                TelemetryRegistry.getAndIncrementIntUpdater(WipDrain.WIP, drain);
                Object gated = MissedSignalDetector.agentTaskGated(LOOP, drain);
                assertTrue(gated != null, "the add from 0 through the updater gated the drain");
                run.agentWatch(gated);
                TelemetryRegistry.incrementAndGetIntUpdater(WipDrain.WIP, drain);
                TelemetryRegistry.getAndAddIntUpdater(WipDrain.WIP, drain, 1);
                onAnotherThread(drain);
                List<String> found = findings(run);
                boolean right = take == 1
                        ? found.size() == 1 && found.get(0).contains("WipDrain stopped draining with work still counted")
                                && found.get(0).contains("the int field of WipDrain") && found.get(0).contains(" holds 2,")
                        : found.isEmpty();
                if (!right) {
                    wrong.put(via + " take " + take, found.toString());
                }
            }
        }
        assertEquals(Map.of(), wrong);
    }

    /**
     * A direct write follows the updater whose add from 0 last found its field (#2105 review): with
     * a second updater on the same field, a drain gated through the second one is taken by the
     * write, not left untaken because the first updater was seen first.
     */
    @Test
    void aDirectWriteFollowsTheLatestUpdaterOnItsField() throws InterruptedException {
        run();
        WipDrain first = new WipDrain(1, WipDrain.Take.ADD);
        KEPT.add(first);
        TelemetryRegistry.getAndIncrementIntUpdater(WipDrain.WIP, first); // the first updater finds the field at 0
        MissedSignalDetector.agentScheduleAnswered();
        MissedSignalDetector run = run();
        WipDrain drain = new WipDrain(1, WipDrain.Take.WRITE);
        KEPT.add(drain);
        TelemetryRegistry.getAndIncrementIntUpdater(WipDrain.WIP_AGAIN, drain);
        Object gated = MissedSignalDetector.agentTaskGated(LOOP, drain);
        assertTrue(gated != null, "the add from 0 through the second updater gated the drain");
        run.agentWatch(gated);
        TelemetryRegistry.incrementAndGetIntUpdater(WipDrain.WIP_AGAIN, drain);
        TelemetryRegistry.getAndAddIntUpdater(WipDrain.WIP_AGAIN, drain, 1);
        onAnotherThread(drain);
        List<String> found = findings(run);
        assertEquals(1, found.size(), "the write took one of three through the second updater's field: " + found);
    }

    /**
     * A direct write whose owner the remembered updater cannot read is not followed and never throws
     * (#2105 review): the user's own write runs after the hook.
     */
    @Test
    void aDirectWriteOnAnOwnerTheUpdaterCannotReadIsIgnored() {
        WipDrain drain = new WipDrain(1, WipDrain.Take.ADD);
        KEPT.add(drain);
        TelemetryRegistry.getAndIncrementIntUpdater(WipDrain.WIP, drain); // remembers the field
        MissedSignalDetector.agentScheduleAnswered();
        assertDoesNotThrow(() -> TelemetryRegistry.volatileStore(new Object(), 0, WipDrain.WIP_FIELD));
        assertDoesNotThrow(() -> TelemetryRegistry.volatileStore("a string", 0L, WipDrain.WIP_FIELD));
    }

    /**
     * A swap through the updater opens no gate (#2105 review), as on an {@code AtomicInteger}: a
     * flag field raised from 0 to 1 by compareAndSet or getAndSet before the schedule gates nothing.
     */
    @Test
    void aFieldUpdaterSwapFromZeroOpensNoGate() {
        run();
        MissedSignalDetector.agentScheduleAnswered(); // no add left over from another test on this thread
        WipDrain cas = new WipDrain(1, WipDrain.Take.ADD);
        WipDrain set = new WipDrain(1, WipDrain.Take.ADD);
        KEPT.add(cas);
        KEPT.add(set);
        assertTrue(TelemetryRegistry.compareAndSetIntUpdater(WipDrain.WIP, cas, 0, 1));
        assertNull(MissedSignalDetector.agentTaskGated(LOOP, cas), "compareAndSet from 0 opened a gate");
        assertEquals(0, TelemetryRegistry.getAndSetIntUpdater(WipDrain.WIP, set, 1));
        assertNull(MissedSignalDetector.agentTaskGated(LOOP, set), "getAndSet from 0 opened a gate");
    }

    /**
     * A field counter's add and swap hand back the gate's token (#2105 review), which is what a run
     * watches when its threads only add to a gate opened outside it: the same token for both, and
     * watching it is what makes the stalled drain reported.
     */
    @Test
    void aFieldCounterAddOrSwapHandsBackItsGatesToken() throws InterruptedException {
        MissedSignalDetector run = run();
        WipDrain drain = new WipDrain(1, WipDrain.Take.ADD);
        KEPT.add(drain);
        TelemetryRegistry.getAndIncrementIntUpdater(WipDrain.WIP, drain);
        assertTrue(MissedSignalDetector.agentTaskGated(LOOP, drain) != null, "the add from 0 gated the drain");
        WipDrain.WIP.set(drain, 2);
        Object added = MissedSignalDetector.agentUpdaterAdded(drain, WipDrain.WIP, 1, 1);
        assertTrue(added != null, "an add on a field gate hands back its token");
        WipDrain.WIP.set(drain, 3);
        assertEquals(added, MissedSignalDetector.agentUpdaterSwapped(drain, WipDrain.WIP, 2, 3));
        onAnotherThread(drain);
        assertEquals(List.of(), findings(run), "nothing watched yet");
        run.agentWatch(added);
        assertEquals(1, findings(run).size(), "the watched token names the stalled drain");
    }

    /**
     * The three entry points 1.15.2 published keep their descriptors (#2105 review): the token forms
     * sit beside them, and removing an overload would rebind every caller here silently.
     */
    @Test
    void theEntryPointsOf1152KeepTheirDescriptors() throws NoSuchMethodException {
        assertEquals(AtomicInteger.class, MissedSignalDetector.class
                .getMethod("agentTaskScheduled", java.util.concurrent.Executor.class, Runnable.class).getReturnType());
        assertEquals(void.class, MissedSignalDetector.class.getMethod("agentScheduleRefused", AtomicInteger.class).getReturnType());
        assertEquals(void.class, MissedSignalDetector.class.getMethod("agentWatch", AtomicInteger.class).getReturnType());
    }

    /**
     * A field counter's add set aside for a schedule call that threw is put back with its updater
     * (#2105 review): the fallback execute in the catch is still gated by it.
     */
    @Test
    void aFieldCounterAddSetAsideComesBackWithItsUpdater() {
        run();
        WipDrain drain = new WipDrain(1, WipDrain.Take.ADD);
        KEPT.add(drain);
        TelemetryRegistry.getAndIncrementIntUpdater(WipDrain.WIP, drain);
        MissedSignalDetector.agentScheduleCalling();
        MissedSignalDetector.agentScheduleThrew();
        assertTrue(MissedSignalDetector.agentTaskGated(LOOP, drain) != null, "the add put back did not gate the fallback");
        assertTrue(MissedSignalDetector.gates(drain, WipDrain.WIP));
    }

    /**
     * Two counter fields of one object are two counters (#2105): a take from {@code other} is no
     * take from the gate {@code wip} opened, so that gate, never taken from, stays unjudged.
     */
    @Test
    void anotherFieldOfTheSameObjectIsAnotherCounter() throws InterruptedException {
        MissedSignalDetector run = run();
        WipDrain drain = new WipDrain(1, WipDrain.Take.OTHER);
        KEPT.add(drain);
        TelemetryRegistry.getAndIncrementIntUpdater(WipDrain.WIP, drain);
        Object gated = MissedSignalDetector.agentTaskGated(LOOP, drain);
        assertTrue(gated != null, "the add from 0 gated the drain");
        run.agentWatch(gated);
        TelemetryRegistry.incrementAndGetIntUpdater(WipDrain.WIP, drain);
        drain.other = 5;
        onAnotherThread(drain);
        assertEquals(List.of(), findings(run), "a take from another field was read as the drain's");
        assertTrue(MissedSignalDetector.gates(drain, WipDrain.WIP) && !MissedSignalDetector.gates(drain, WipDrain.OTHER));
    }

    /** A scheduler that remembers the task its decorateTask was handed. */
    static final class Decorating extends ScheduledThreadPoolExecutor {
        final AtomicReference<Runnable> decorated = new AtomicReference<>();

        Decorating() {
            super(1);
        }

        @Override
        protected <V> java.util.concurrent.RunnableScheduledFuture<V> decorateTask(Runnable runnable,
                java.util.concurrent.RunnableScheduledFuture<V> task) {
            decorated.set(runnable);
            return task;
        }
    }

    /**
     * Behind an {@code Executors.unconfigurableScheduledExecutorService} wrapper the re-arm is
     * carried on the JDK's own scheduler, and never handed to a subclass's decorateTask (#2148 review).
     */
    @Test
    void aReArmBehindAnExecutorsWrapperIsCarriedOnlyOnTheJdksOwnScheduler() throws InterruptedException {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        Decorating decorating = new Decorating();
        try {
            ScheduledExecutorService wrapped = AgentConcurrencyUtilHooks.unconfigurableScheduledExecutorService(scheduler);
            MissedSignalDetector run = run();
            AtomicInteger counter = new AtomicInteger();
            CountDownLatch backedOff = new CountDownLatch(1);
            Runnable drain = backingOffDrain(wrapped, counter, new AtomicInteger(), backedOff, new AtomicReference<>());
            add(counter, 1, run);
            AgentConcurrencyUtilHooks.execute(scheduler, drain);
            run.agentWatch(counter);
            add(counter, 1, run);
            add(counter, 1, run);
            assertTrue(backedOff.await(10, TimeUnit.SECONDS), "pass 2 never ran");
            Thread.sleep(100);
            assertEquals(List.of(), findings(run), "the wrapper's scheduler carried the drain to pass 2");

            // Nested wrappers resolve layer by layer. A factory-built wrapper (Executors$Delegated...)
            // resolves through the delegate() read executesInvisibly uses, which needs the package
            // the agent opens; the agent suite exercises that read (#1269) but asserts no carry.
            ScheduledExecutorService nested = AgentConcurrencyUtilHooks.unconfigurableScheduledExecutorService(
                    AgentConcurrencyUtilHooks.unconfigurableScheduledExecutorService(scheduler));
            AtomicInteger viaNested = new AtomicInteger();
            CountDownLatch nestedBackedOff = new CountDownLatch(1);
            Runnable nestedDrain = backingOffDrain(nested, viaNested, new AtomicInteger(), nestedBackedOff,
                    new AtomicReference<>());
            add(viaNested, 1, run);
            AgentConcurrencyUtilHooks.execute(scheduler, nestedDrain);
            run.agentWatch(viaNested);
            add(viaNested, 2, run);
            assertTrue(nestedBackedOff.await(10, TimeUnit.SECONDS), "pass 2 never ran behind two wrappers");
            Thread.sleep(100);
            settled(scheduler);
            assertEquals(List.of(), findings(run), "two wrappers deep the scheduler still carried the drain");

            ScheduledExecutorService wrappedSubclass =
                    AgentConcurrencyUtilHooks.unconfigurableScheduledExecutorService(decorating);
            AtomicInteger other = new AtomicInteger();
            CountDownLatch scheduled = new CountDownLatch(1);
            Runnable[] reArm = new Runnable[1];
            Runnable subclassDrain = () -> {
                add(other, -1, null);
                reArm[0] = () -> { };
                AgentConcurrencyUtilHooks.schedule(wrappedSubclass, reArm[0], 1, TimeUnit.HOURS);
                scheduled.countDown();
            };
            add(other, 1, run);
            AgentConcurrencyUtilHooks.execute(scheduler, subclassDrain);
            run.agentWatch(other);
            assertTrue(scheduled.await(10, TimeUnit.SECONDS), "the subclass drain never ran");
            assertTrue(decorating.decorated.get() == reArm[0], // NOPMD CompareObjectsWithEquals - the very task
                    "a subclass's decorateTask is handed the caller's task: " + decorating.decorated.get());
        } finally {
            scheduler.shutdownNow();
            decorating.shutdownNow();
        }
    }

    /** A pass that takes, schedules only a timeout declared elsewhere and stops is still judged (#2148 review). */
    @Test
    void aPassThatSchedulesOnlyAnotherClasssTimeoutStaysJudged() throws InterruptedException {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        try {
            MissedSignalDetector run = run();
            AtomicInteger counter = new AtomicInteger();
            CountDownLatch passed = new CountDownLatch(1);
            Runnable drain = () -> {
                add(counter, -1, null);
                AgentConcurrencyUtilHooks.schedule(scheduler, Timeouts.timeout(), 1, TimeUnit.HOURS);
                passed.countDown();
            };
            add(counter, 1, run);
            AgentConcurrencyUtilHooks.execute(scheduler, drain);
            run.agentWatch(counter);
            add(counter, 1, run);
            add(counter, 1, run);
            assertTrue(passed.await(10, TimeUnit.SECONDS), "the pass never ran");
            settled(scheduler);
            List<String> found = findings(run);
            assertEquals(1, found.size(), "a timeout of another class is no re-arm: " + found);
        } finally {
            scheduler.shutdownNow();
        }
    }

    /** A delayed schedule the scheduler refuses leaves the add for a fallback execute (#2105 review). */
    @Test
    void aRefusedDelayedScheduleLeavesTheAddForAFallback() {
        ScheduledThreadPoolExecutor shutDown = new ScheduledThreadPoolExecutor(1);
        shutDown.shutdownNow();
        run();
        AtomicInteger counter = new AtomicInteger();
        Drain drain = new Drain(counter, 1, new CountDownLatch(0));
        add(counter, 1, null);
        assertThrows(java.util.concurrent.RejectedExecutionException.class,
                () -> AgentConcurrencyUtilHooks.schedule(shutDown, drain, 1, TimeUnit.MILLISECONDS));
        Object gated = MissedSignalDetector.agentTaskScheduled(LOOP, drain);
        try {
            assertEquals(counter, gated, "the fallback execute in the catch is gated by the add");
        } finally {
            if (gated != null) {
                MissedSignalDetector.agentScheduleRefused(gated);
            }
        }
    }

    /**
     * A stage whose executor refuses its task comes back already failed, since the JDK catches the
     * refusal (#2154): the add before it is left for a fallback, as a refused execute leaves it, and
     * an accepted stage still answers it. The static runAsync throws the refusal instead, which
     * leaves the add the same way.
     */
    @Test
    void aRefusedStageLeavesTheAddForAFallback() {
        ThreadPoolExecutor shutDown = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        shutDown.shutdownNow();
        run();
        CompletableFuture<Object> done = CompletableFuture.completedFuture(null);
        AtomicInteger counter = new AtomicInteger();
        Drain drain = new Drain(counter, 1, new CountDownLatch(0));
        add(counter, 1, null);
        CompletableFuture<Void> refused = AgentConcurrencyUtilHooks.thenRunAsync(done, drain, shutDown);
        assertTrue(refused.isCompletedExceptionally(), "the JDK fails the stage rather than throw");
        assertFallbackGated(counter, drain, "a refused thenRunAsync");

        AtomicInteger direct = new AtomicInteger();
        Drain directDrain = new Drain(direct, 1, new CountDownLatch(0));
        add(direct, 1, null);
        assertThrows(java.util.concurrent.RejectedExecutionException.class,
                () -> AgentConcurrencyUtilHooks.runAsync(directDrain, shutDown), "runAsync throws the refusal");
        assertFallbackGated(direct, directDrain, "a refused runAsync");

        AtomicInteger accepted = new AtomicInteger();
        add(accepted, 1, null);
        AgentConcurrencyUtilHooks.thenRunAsync(done, () -> { }, Runnable::run).join();
        assertNull(MissedSignalDetector.agentTaskScheduled(LOOP, new Drain(accepted, 1, new CountDownLatch(0))),
                "an accepted stage answered the add");
    }

    /**
     * A minimal stage (CompletableFuture.completedStage and the stages derived from it) refuses
     * isCompletedExceptionally with UnsupportedOperationException; the refusal probe of #2154 must
     * not turn that into a throw out of a woven *Async call (#2154 review), and still reads a
     * refused minimal stage.
     */
    @Test
    @SuppressWarnings("unchecked")
    void theRefusalProbeNeverThrowsOnAMinimalStage() {
        ThreadPoolExecutor shutDown = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        shutDown.shutdownNow();
        run();
        CompletableFuture<Object> minimal = (CompletableFuture<Object>) (Object) CompletableFuture.completedStage((Object) 1);
        AtomicInteger counter = new AtomicInteger();
        add(counter, 1, null);                           // an add set aside, so the probe runs
        assertEquals(1, AgentConcurrencyUtilHooks.thenApplyAsync(minimal, x -> x).toCompletableFuture().join());
        add(counter, 1, null);
        assertEquals(1, AgentConcurrencyUtilHooks.handleAsync(minimal, (x, e) -> x, Runnable::run)
                .toCompletableFuture().join());
        add(counter, 1, null);
        AgentConcurrencyUtilHooks.thenRunAsync(minimal, () -> { }, Runnable::run).toCompletableFuture().join();

        AtomicInteger refusedCounter = new AtomicInteger();
        Drain drain = new Drain(refusedCounter, 1, new CountDownLatch(0));
        add(refusedCounter, 1, null);
        AgentConcurrencyUtilHooks.thenRunAsync(minimal, drain, shutDown);
        assertFallbackGated(refusedCounter, drain, "a refused thenRunAsync on a minimal stage");
    }

    private static void assertFallbackGated(AtomicInteger counter, Drain drain, String after) {
        Object gated = MissedSignalDetector.agentTaskScheduled(LOOP, drain);
        try {
            assertEquals(counter, gated, "the fallback execute after " + after + " is gated by the add");
        } finally {
            if (gated != null) {
                MissedSignalDetector.agentScheduleRefused(gated);
            }
        }
    }

    /** A re-arm the scheduler refuses defers nothing: the drain is still judged (#2105 review). */
    @Test
    void aRefusedReArmDefersNothing() throws InterruptedException {
        ScheduledThreadPoolExecutor shutDown = new ScheduledThreadPoolExecutor(1);
        shutDown.shutdownNow();
        MissedSignalDetector run = run();
        AtomicInteger counter = new AtomicInteger();
        Drain drain = produce(counter, 3, 1, run);
        onAnotherThread(() -> {
            drain.run();
            assertThrows(java.util.concurrent.RejectedExecutionException.class,
                    () -> AgentConcurrencyUtilHooks.schedule(shutDown, drain, 1, TimeUnit.HOURS));
        });
        List<String> found = findings(run);
        assertEquals(1, found.size(), "nothing was queued, so nothing comes back: " + found);
    }

    /** With every gate slot taken, an add from 0 and a delayed schedule evict no gate (#2105 review). */
    @Test
    void aDelayedScheduleAtCapacityEvictsNoGate() {
        ScheduledThreadPoolExecutor queuesNothing = queuesNothing();
        try {
            run();
            while (MissedSignalDetector.drainGates() < MissedSignalDetector.MAX_DRAIN_GATES) {
                produce(new AtomicInteger(), 1, 1, null);
            }
            AtomicInteger debounced = new AtomicInteger();
            add(debounced, 1, null);
            AgentConcurrencyUtilHooks.schedule(queuesNothing, new Drain(debounced, 1, new CountDownLatch(0)),
                    1, TimeUnit.HOURS);
            assertEquals(MissedSignalDetector.MAX_DRAIN_GATES, MissedSignalDetector.drainGates(),
                    "the delayed schedule opened a gate, which evicted a real one, and withdrew its own");
            assertFalse(MissedSignalDetector.gates(debounced));
        } finally {
            queuesNothing.shutdownNow();
        }
    }

    /**
     * A drain that re-arms its own task with a delay, work still counted, is not judged stalled
     * before the delay ends (#2105 review); once it has ended with nothing run, it is. Another
     * drain of the same class, stalled before the re-arm, is still reported: the re-arm defers only
     * the gate of the very task scheduled.
     */
    @Test
    void aDrainReArmedWithADelayIsJudgedOnlyAfterTheDelay() throws InterruptedException {
        ScheduledThreadPoolExecutor queuesNothing = queuesNothing();
        try {
            MissedSignalDetector run = run();
            AtomicInteger abandonedCounter = new AtomicInteger();
            onAnotherThread(produce(abandonedCounter, 5, 1, run)); // takes 1 of 5 and never comes back
            AtomicInteger counter = new AtomicInteger();
            Drain drain = produce(counter, 3, 1, run);
            onAnotherThread(() -> {
                drain.run();                         // takes 1 of 3, the window is full
                AgentConcurrencyUtilHooks.schedule(queuesNothing, drain, 1, TimeUnit.HOURS);
            });
            List<String> before = findings(run);
            assertEquals(1, before.size(), "only the other Drain, which is not coming back: " + before);
            assertTrue(before.get(0).contains(" holds 4,"), before.get(0));

            AtomicInteger never = new AtomicInteger();
            Drain forever = produce(never, 3, 1, run);
            onAnotherThread(() -> {
                forever.run();
                AgentConcurrencyUtilHooks.schedule(queuesNothing, forever, Long.MAX_VALUE, TimeUnit.NANOSECONDS);
            });
            assertEquals(1, findings(run).size(), "a re-arm with the longest delay overflows no deadline: "
                    + findings(run));

            AtomicInteger brief = new AtomicInteger();
            Drain shortly = produce(brief, 3, 1, run);
            onAnotherThread(() -> {
                shortly.run();
                AgentConcurrencyUtilHooks.schedule(queuesNothing, shortly, 50, TimeUnit.MILLISECONDS);
            });
            Thread.sleep(200);
            List<String> found = findings(run);
            assertEquals(2, found.size(), "the 50 ms are over and nothing ran: " + found);
            assertTrue(found.stream().anyMatch(f -> f.contains(" holds 2,")), found.toString());
        } finally {
            queuesNothing.shutdownNow();
        }
    }

    /**
     * A refused submit and a schedule that throws withdraw the gate they opened ahead of the call
     * (#2105), as a refused {@code execute} does: no gate is left behind.
     */
    @Test
    void aRefusedSubmitOrAThrowingScheduleWithdrawsItsGate() {
        run();
        ScheduledThreadPoolExecutor shutDown = new ScheduledThreadPoolExecutor(1);
        shutDown.shutdownNow();
        ScheduledThreadPoolExecutor throwing = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
                throw new IllegalStateException("refused");
            }
        };
        try {
            AtomicInteger submitted = new AtomicInteger();
            add(submitted, 1, null);
            assertThrows(java.util.concurrent.RejectedExecutionException.class,
                    () -> AgentConcurrencyUtilHooks.submit(shutDown, new Drain(submitted, 1, new CountDownLatch(0))));
            AtomicInteger resulted = new AtomicInteger();
            add(resulted, 1, null);
            assertThrows(java.util.concurrent.RejectedExecutionException.class,
                    () -> AgentConcurrencyUtilHooks.submit(shutDown, new Drain(resulted, 1, new CountDownLatch(0)), "r"));
            AtomicInteger scheduled = new AtomicInteger();
            add(scheduled, 1, null);
            assertThrows(IllegalStateException.class,
                    () -> AgentConcurrencyUtilHooks.schedule(throwing, new Drain(scheduled, 1, new CountDownLatch(0)),
                            0, TimeUnit.MILLISECONDS));
            assertFalse(MissedSignalDetector.gates(submitted), "the refused submit's gate outlived the call");
            assertFalse(MissedSignalDetector.gates(resulted), "the refused submit's gate outlived the call");
            assertFalse(MissedSignalDetector.gates(scheduled), "the throwing schedule's gate outlived the call");
        } finally {
            throwing.shutdownNow();
        }
    }

    /** {@return the findings of a drain scheduled through the hook that takes 2 of 3 and returns} */
    private static List<String> stalledAfterSchedule(ScheduledExecutorService on, long delayMillis)
            throws InterruptedException {
        MissedSignalDetector run = run();
        AtomicInteger counter = new AtomicInteger();
        Drain drain = new Drain(counter, 2, new CountDownLatch(0));
        add(counter, 1, run);
        AgentConcurrencyUtilHooks.schedule(on, drain, delayMillis, TimeUnit.MILLISECONDS);
        add(counter, 1, run);
        add(counter, 1, run);
        onAnotherThread(drain);
        add(counter, 1, run);
        return findings(run);
    }

    @Test
    void aDrainThatTakesTheCounterToZeroIsSilent() throws InterruptedException {
        MissedSignalDetector run = run();
        AtomicInteger counter = new AtomicInteger();
        onAnotherThread(produce(counter, 3, 3, run));

        assertEquals(List.of(), findings(run));
        assertFalse(run.analyze().hasIssues());
    }

    @Test
    void aRescheduledDrainThatTakesNothingIsReported() throws InterruptedException {
        MissedSignalDetector run = run();
        AtomicInteger counter = new AtomicInteger();
        Drain drain = produce(counter, 5, 2, run);
        onAnotherThread(() -> {
            drain.run();                 // the window takes 2 of 5
            schedule(drain, null);       // and schedules itself again, which finds the window full
        });

        List<String> found = findings(run);
        assertEquals(1, found.size(), found::toString);
        assertTrue(found.get(0).contains(" holds 3,") && found.get(0).contains("left 3,"), found.get(0));
    }

    @Test
    void aDrainStillRunningItsTaskIsSilent() throws InterruptedException {
        MissedSignalDetector run = run();
        AtomicInteger counter = new AtomicInteger();
        produce(counter, 3, 1, run);
        CountDownLatch hold = new CountDownLatch(1);
        Drain busy = new Drain(counter, 1, hold);
        Thread drainer = new Thread(busy, "busy-drainer");
        drainer.start();
        try {
            assertTrue(busy.took.await(10, TimeUnit.SECONDS));
            assertEquals(List.of(), findings(run), "the drain is still inside its task");
        } finally {
            hold.countDown();
            drainer.join(10_000);
        }
        assertEquals(1, findings(run).size(), "once it returned, the 2 left are abandoned");
    }

    @Test
    void aStallShorterThanTheThresholdIsSilent() throws InterruptedException {
        MissedSignalDetector run = new MissedSignalDetector(Duration.ofHours(1));
        AtomicInteger counter = new AtomicInteger();
        onAnotherThread(produce(counter, 3, 2, run));

        assertEquals(List.of(), findings(run));
    }

    @Test
    void aCounterNoDrainEverTookFromIsSilent() {
        MissedSignalDetector run = run();
        AtomicInteger counter = new AtomicInteger();
        produce(counter, 3, 2, run);     // scheduled, never run: a stuck executor, not this bug

        assertEquals(List.of(), findings(run));
    }

    @Test
    void anAddBetweenTheZeroAddAndTheScheduleOpensNoGate() throws InterruptedException {
        MissedSignalDetector run = run();
        AtomicInteger counter = new AtomicInteger();
        add(counter, 1, run);
        add(new AtomicInteger(5), 1, run);   // the schedule below is not the zero add's
        Drain drain = new Drain(counter, 1, new CountDownLatch(0));
        schedule(drain, run);
        add(counter, 1, run);
        onAnotherThread(drain);

        assertEquals(List.of(), findings(run));
    }

    @Test
    void aScheduleOnAnotherThreadOpensNoGate() throws InterruptedException {
        MissedSignalDetector run = run();
        AtomicInteger counter = new AtomicInteger();
        add(counter, 1, run);            // this thread's add finds 0
        Drain drain = new Drain(counter, 1, new CountDownLatch(0));
        onAnotherThread(() -> schedule(drain, run));
        counter.addAndGet(2);            // work the drain below leaves counted
        onAnotherThread(drain);

        assertEquals(List.of(), findings(run));
    }

    @Test
    void aGateIsJudgedOnlyByARunThatAddedToIt() throws InterruptedException {
        MissedSignalDetector adder = run();
        MissedSignalDetector bystander = run();
        AtomicInteger counter = new AtomicInteger();
        onAnotherThread(produce(counter, 3, 2, adder));

        assertEquals(1, findings(adder).size());
        assertEquals(List.of(), findings(bystander));
    }

    @Test
    void anEvictedGateIsNoLongerJudged() throws InterruptedException {
        MissedSignalDetector run = run();
        AtomicInteger first = new AtomicInteger();
        onAnotherThread(produce(first, 3, 2, run));
        AtomicInteger[] others = new AtomicInteger[MissedSignalDetector.MAX_DRAIN_GATES];
        for (int i = 0; i < others.length; i++) {
            others[i] = new AtomicInteger();
            produce(others[i], 1, 1, null);
        }

        AtomicInteger newest = new AtomicInteger();
        onAnotherThread(produce(newest, 3, 2, run));

        List<String> found = findings(run);
        assertEquals(1, found.size(), "the first gate is let go, its drains no longer seen, and the newest is "
                + "still judged: " + found);
        assertTrue(found.get(0).contains(" holds 1,"), found.get(0));
        assertTrue(MissedSignalDetector.drainGates() <= MissedSignalDetector.MAX_DRAIN_GATES);
    }
    @Test
    void aLambdaDrainStillRunningIsSilent() throws InterruptedException {
        MissedSignalDetector run = run();
        AtomicInteger counter = new AtomicInteger();
        CountDownLatch took = new CountDownLatch(1);
        CountDownLatch hold = new CountDownLatch(1);
        Runnable drain = () -> {
            add(counter, -1, null);
            took.countDown();
            try {
                hold.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        add(counter, 1, run);
        schedule(drain, run);
        add(counter, 1, run);
        Thread drainer = new Thread(drain, "lambda-drainer");
        drainer.start();
        try {
            assertTrue(took.await(10, TimeUnit.SECONDS));
            assertEquals(List.of(), findings(run), "the lambda's frame is in its declaring class");
        } finally {
            hold.countDown();
            drainer.join(10_000);
        }
        List<String> found = findings(run);
        assertEquals(1, found.size(), found::toString);
        assertTrue(found.get(0).startsWith("a lambda in MissedSignalDrainTest stopped draining"), found.get(0));
    }

    @Test
    void aDrainOnAnotherPoolThreadIsSilent() throws InterruptedException {
        MissedSignalDetector run = run();
        AtomicInteger counter = new AtomicInteger();
        Drain first = produce(counter, 3, 1, run);
        onAnotherThread(first);          // one pool thread took 1 and returned
        CountDownLatch hold = new CountDownLatch(1);
        Drain second = new Drain(counter, 0, hold);
        Thread other = new Thread(second, "other-pool-thread");
        other.start();                   // another is inside the task, about to take
        try {
            assertTrue(second.took.await(10, TimeUnit.SECONDS));
            assertEquals(List.of(), findings(run), "a drain is running, though not on the thread that took last");
        } finally {
            hold.countDown();
            other.join(10_000);
        }
    }

    @Test
    void theStallIsTimedFromTheLatestAddThatFoundZero() throws InterruptedException {
        MissedSignalDetector run = new MissedSignalDetector(Duration.ofMillis(200));
        AtomicInteger counter = new AtomicInteger();
        Drain drain = produce(counter, 2, 2, run);
        onAnotherThread(drain);          // takes it to 0
        Thread.sleep(300);
        add(counter, 1, run);            // finds 0: a drain is owed from now
        schedule(drain, run);

        assertEquals(List.of(), findings(run), "the drain was scheduled just now, not 300 ms ago");
        Thread.sleep(300);
        List<String> found = findings(run);
        assertEquals(1, found.size(), "a schedule nothing ran for 300 ms reads the same as one that ran and took nothing");
        assertTrue(found.get(0).contains("left 0,"), found.get(0));
    }

    @Test
    void aCounterTakenFromOutsideItsTaskIsNoGate() throws InterruptedException {
        MissedSignalDetector run = run();
        AtomicInteger subscribers = new AtomicInteger();
        produce(subscribers, 3, 1, run); // the first subscriber's add, then an unrelated schedule
        onAnotherThread(() -> add(subscribers, -1, null)); // one unsubscribes, outside any task

        assertEquals(List.of(), findings(run));
    }

    @Test
    void aCounterThatSchedulesItsTaskFromAboveZeroIsNoGate() throws InterruptedException {
        MissedSignalDetector run = run();
        AtomicInteger inFlight = new AtomicInteger();
        Drain first = new Drain(inFlight, 1, new CountDownLatch(0));
        add(inFlight, 1, run);
        schedule(first, run);
        add(inFlight, 1, run);           // finds 1 and schedules all the same: tasks in flight
        schedule(new Drain(inFlight, 1, new CountDownLatch(0)), run);
        add(inFlight, 1, run);
        onAnotherThread(first);

        assertEquals(List.of(), findings(run));
    }
    /**
     * A drain whose work-in-progress counter is a {@code long}, an {@code AtomicLong} or a field an
     * {@code AtomicLongFieldUpdater} moves, as some hand-rolled drains count requests: it takes
     * {@code take} through the woven {@code addAndGet}, a {@code compareAndSet} loop,
     * {@code getAndSet}, {@code updateAndGet}, a loop of the plain {@code weakCompareAndSet}, or
     * {@code set} or {@code lazySet} of the value it read minus {@code take}.
     */
    static final class LongDrain implements Runnable {
        enum Take { ADD, SWAP, SET, UPDATE, WEAK, STORE, LAZY, WRITE }

        static final java.util.concurrent.atomic.AtomicLongFieldUpdater<LongDrain> WIP =
                java.util.concurrent.atomic.AtomicLongFieldUpdater.newUpdater(LongDrain.class, "wip");

        static {
            TelemetryRegistry.atomicUpdaterBound(WIP, LongDrain.class.getName() + ".wip");
        }
        final java.util.concurrent.atomic.AtomicLong counter = new java.util.concurrent.atomic.AtomicLong();
        volatile long wip;
        private final long take;
        private final Take via;
        private final boolean field;

        LongDrain(long take, Take via, boolean field) {
            this.take = take;
            this.via = via;
            this.field = field;
        }

        /** An add through the woven hook of this drain's counter: {@code getAndAdd}, or {@code getAndIncrement} for 1. */
        void add(long delta) {
            if (field) {
                if (delta == 1) {
                    TelemetryRegistry.getAndIncrementLongUpdater(WIP, this);
                } else {
                    TelemetryRegistry.getAndAddLongUpdater(WIP, this, delta);
                }
            } else if (delta == 1) {
                TelemetryRegistry.getAndIncrementAtomicLong(counter);
            } else {
                TelemetryRegistry.getAndAddAtomicLong(counter, delta);
            }
        }

        @Override
        public void run() {
            if (field) {
                switch (via) {
                    case ADD -> TelemetryRegistry.addAndGetLongUpdater(WIP, this, -take);
                    case UPDATE -> TelemetryRegistry.updateAndGetLongUpdater(WIP, this, v -> v - take);
                    case SET -> TelemetryRegistry.getAndSetLongUpdater(WIP, this, WIP.get(this) - take); // one thread takes
                    case SWAP -> {
                        long seen;
                        do {
                            seen = WIP.get(this);
                        } while (!TelemetryRegistry.compareAndSetLongUpdater(WIP, this, seen, seen - take));
                    }
                    case WEAK -> {
                        long seen;
                        do {
                            seen = WIP.get(this);
                        } while (!TelemetryRegistry.weakCompareAndSetLongUpdater(WIP, this, seen, seen - take));
                    }
                    case STORE -> TelemetryRegistry.setLongUpdater(WIP, this, WIP.get(this) - take);
                    case LAZY -> TelemetryRegistry.lazySetLongUpdater(WIP, this, WIP.get(this) - take);
                    case WRITE -> { // a direct write to the field, as the weaver hooks every volatile store
                        long left = wip - take;
                        TelemetryRegistry.volatileStore(this, left, LongDrain.class.getName() + ".wip");
                        wip = left;
                    }
                }
                return;
            }
            switch (via) {
                case ADD -> TelemetryRegistry.addAndGetAtomicLong(counter, -take);
                case UPDATE -> TelemetryRegistry.updateAndGetAtomicLong(counter, v -> v - take);
                case SET -> TelemetryRegistry.getAndSetAtomicLong(counter, counter.get() - take);
                case SWAP -> {
                    long seen;
                    do {
                        seen = counter.get();
                    } while (!TelemetryRegistry.compareAndSetAtomicLong(counter, seen, seen - take));
                }
                case WEAK -> {
                    long seen;
                    do {
                        seen = counter.get();
                    } while (!TelemetryRegistry.weakCompareAndSetAtomicLong(counter, seen, seen - take));
                }
                case STORE -> TelemetryRegistry.setAtomicLong(counter, counter.get() - take);
                case LAZY -> TelemetryRegistry.lazySetAtomicLong(counter, counter.get() - take);
                case WRITE -> throw new IllegalStateException("an AtomicLong has no field to write");
            }
        }
    }

    /**
     * A {@code long} counter gates its drain like an {@code int} one (#2105), on an {@code AtomicLong}
     * and on a field an {@code AtomicLongFieldUpdater} moves: three adds, the first from 0 scheduling
     * the drain, then a take of one is reported, a take of all three is not, whether the drain takes
     * through addAndGet, a compareAndSet loop, getAndSet, updateAndGet, a weakCompareAndSet loop, set
     * or lazySet, or, on the field, a direct write.
     */
    @Test
    void aLongCounterGatesItsDrain() throws InterruptedException {
        Map<String, String> wrong = new LinkedHashMap<>();
        for (boolean field : new boolean[] {false, true}) {
            for (LongDrain.Take via : LongDrain.Take.values()) {
                if (via == LongDrain.Take.WRITE && !field) {
                    continue; // an AtomicLong has no field to write
                }
                for (long take : new long[] {1, 3}) {
                    MissedSignalDetector run = run();
                    MissedSignalDetector.agentScheduleAnswered(); // no add left over from another test on this thread
                    LongDrain drain = new LongDrain(take, via, field);
                    KEPT.add(drain);
                    drain.add(1);
                    Object gated = MissedSignalDetector.agentTaskGated(LOOP, drain);
                    String name = (field ? "field " : "AtomicLong ") + via + " take " + take;
                    if (gated == null) {
                        wrong.put(name, "the add from 0 gated nothing");
                        continue;
                    }
                    run.agentWatch(gated);
                    drain.add(1);
                    drain.add(1);
                    onAnotherThread(drain);
                    List<String> found = findings(run);
                    String counter = field ? "the long field of LongDrain that an AtomicLongFieldUpdater moves"
                            : "the AtomicLong";
                    boolean right = take == 1
                            ? found.size() == 1 && found.get(0).contains("LongDrain stopped draining with work still counted")
                                    && found.get(0).contains(counter) && found.get(0).contains(" holds 2,")
                            : found.isEmpty();
                    if (!right) {
                        wrong.put(name, found.toString());
                    }
                }
            }
        }
        assertEquals(Map.of(), wrong);
    }

    /**
     * A swap of a {@code long} counter from 0 opens no gate (#2105), as on an {@code int} one: a flag
     * raised by compareAndSet or getAndSet before the schedule is no work-in-progress counter.
     */
    @Test
    void aLongSwapFromZeroOpensNoGate() {
        run();
        MissedSignalDetector.agentScheduleAnswered();
        LongDrain atomic = new LongDrain(1, LongDrain.Take.ADD, false);
        LongDrain field = new LongDrain(1, LongDrain.Take.ADD, true);
        KEPT.add(atomic);
        KEPT.add(field);
        assertTrue(TelemetryRegistry.compareAndSetAtomicLong(atomic.counter, 0, 1));
        assertNull(MissedSignalDetector.agentTaskGated(LOOP, atomic), "compareAndSet from 0 opened a gate");
        assertEquals(0L, TelemetryRegistry.getAndSetLongUpdater(LongDrain.WIP, field, 1));
        assertNull(MissedSignalDetector.agentTaskGated(LOOP, field), "getAndSet from 0 opened a gate");
    }
    /** Each woven swap, update or store of an {@code AtomicLong}, moving it from {@code v[0]} to {@code v[1]} (#2105). */
    static Map<String, java.util.function.BiConsumer<java.util.concurrent.atomic.AtomicLong, long[]>> longSwaps() {
        Map<String, java.util.function.BiConsumer<java.util.concurrent.atomic.AtomicLong, long[]>> forms = new LinkedHashMap<>();
        forms.put("compareAndSet", (c, v) -> TelemetryRegistry.compareAndSetAtomicLong(c, v[0], v[1]));
        forms.put("weakCompareAndSet", (c, v) -> TelemetryRegistry.weakCompareAndSetAtomicLong(c, v[0], v[1]));
        forms.put("weakCompareAndSetPlain", (c, v) -> TelemetryRegistry.weakCompareAndSetPlainAtomicLong(c, v[0], v[1]));
        forms.put("weakCompareAndSetVolatile", (c, v) -> TelemetryRegistry.weakCompareAndSetVolatileAtomicLong(c, v[0], v[1]));
        forms.put("weakCompareAndSetAcquire", (c, v) -> TelemetryRegistry.weakCompareAndSetAcquireAtomicLong(c, v[0], v[1]));
        forms.put("weakCompareAndSetRelease", (c, v) -> TelemetryRegistry.weakCompareAndSetReleaseAtomicLong(c, v[0], v[1]));
        forms.put("compareAndExchange", (c, v) -> TelemetryRegistry.compareAndExchangeAtomicLong(c, v[0], v[1]));
        forms.put("compareAndExchangeAcquire", (c, v) -> TelemetryRegistry.compareAndExchangeAcquireAtomicLong(c, v[0], v[1]));
        forms.put("compareAndExchangeRelease", (c, v) -> TelemetryRegistry.compareAndExchangeReleaseAtomicLong(c, v[0], v[1]));
        forms.put("getAndSet", (c, v) -> TelemetryRegistry.getAndSetAtomicLong(c, v[1]));
        forms.put("getAndUpdate", (c, v) -> TelemetryRegistry.getAndUpdateAtomicLong(c, x -> v[1]));
        forms.put("updateAndGet", (c, v) -> TelemetryRegistry.updateAndGetAtomicLong(c, x -> v[1]));
        forms.put("getAndAccumulate", (c, v) -> TelemetryRegistry.getAndAccumulateAtomicLong(c, v[1], (x, y) -> y));
        forms.put("accumulateAndGet", (c, v) -> TelemetryRegistry.accumulateAndGetAtomicLong(c, v[1], (x, y) -> y));
        forms.put("set", (c, v) -> TelemetryRegistry.setAtomicLong(c, v[1]));
        forms.put("lazySet", (c, v) -> TelemetryRegistry.lazySetAtomicLong(c, v[1]));
        forms.put("setRelease", (c, v) -> TelemetryRegistry.setReleaseAtomicLong(c, v[1]));
        forms.put("setUnrelated", (c, v) -> TelemetryRegistry.setAtomicLongUnrelated(c, v[1]));
        forms.put("lazySetUnrelated", (c, v) -> TelemetryRegistry.lazySetAtomicLongUnrelated(c, v[1]));
        forms.put("setReleaseUnrelated", (c, v) -> TelemetryRegistry.setReleaseAtomicLongUnrelated(c, v[1]));
        forms.put("setPlain", (c, v) -> TelemetryRegistry.setPlainAtomicLong(c, v[1]));
        forms.put("setOpaque", (c, v) -> TelemetryRegistry.setOpaqueAtomicLong(c, v[1]));
        forms.put("setPlainUnrelated", (c, v) -> TelemetryRegistry.setPlainAtomicLongUnrelated(c, v[1]));
        forms.put("setOpaqueUnrelated", (c, v) -> TelemetryRegistry.setOpaqueAtomicLongUnrelated(c, v[1]));
        return forms;
    }

    /** A drain that takes one off an {@code AtomicLong} from 3 through one woven swap or update form. */
    static final class LongSwappingDrain implements Runnable {
        private final java.util.concurrent.atomic.AtomicLong counter;
        private final java.util.function.BiConsumer<java.util.concurrent.atomic.AtomicLong, long[]> swap;

        LongSwappingDrain(java.util.concurrent.atomic.AtomicLong counter,
                java.util.function.BiConsumer<java.util.concurrent.atomic.AtomicLong, long[]> swap) {
            this.counter = counter;
            this.swap = swap;
        }

        @Override
        public void run() {
            swap.accept(counter, new long[] {3, 2});
        }
    }

    /**
     * On an {@code AtomicLong} an add form gates, every woven swap or update form that lowers it is
     * the drain taking work off (#2105), as {@link #aSwapOnAGatedCounterIsATake} pins for an
     * {@code AtomicInteger}: three adds, then a swap from 3 to 2 inside the drain, is reported once.
     */
    @Test
    void aLongSwapOnAGatedCounterIsATake() throws InterruptedException {
        Map<String, Integer> missed = new LinkedHashMap<>();
        for (Map.Entry<String, java.util.function.BiConsumer<java.util.concurrent.atomic.AtomicLong, long[]>> form
                : longSwaps().entrySet()) {
            MissedSignalDetector run = run();
            MissedSignalDetector.agentScheduleAnswered(); // no add left over from another test on this thread
            java.util.concurrent.atomic.AtomicLong counter = new java.util.concurrent.atomic.AtomicLong();
            KEPT.add(counter);
            LongSwappingDrain drain = new LongSwappingDrain(counter, form.getValue());
            TelemetryRegistry.getAndIncrementAtomicLong(counter);
            Object gated = MissedSignalDetector.agentTaskGated(LOOP, drain);
            if (gated == null) {
                missed.put(form.getKey(), -1);
                continue;
            }
            run.agentWatch(gated);
            TelemetryRegistry.getAndIncrementAtomicLong(counter);
            TelemetryRegistry.getAndIncrementAtomicLong(counter);
            for (int i = 0; i < 100 && counter.get() == 3; i++) { // a weak swap may fail spuriously
                onAnotherThread(drain);
            }
            int found = findings(run).size();
            if (found != 1) {
                missed.put(form.getKey(), found);
            }
        }
        assertEquals(Map.of(), missed, "these forms took one of three inside the drain and were not reported once");
    }
}
