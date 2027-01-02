package se.deversity.asynctest;

import kotlinx.coroutines.scheduling.CoroutineScheduler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.BlockingOnNonBlockingThreadDetector;
import se.deversity.asynctest.diagnostics.BlockingQueueDetector;
import se.deversity.asynctest.diagnostics.CountDownLatchDetector;
import se.deversity.asynctest.diagnostics.LatchMisuseDetector;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.AbstractMap.SimpleEntry;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the woven coordination hooks can report with no hand-written instrumentation at all.
 *
 * <p>These two detectors are classified {@code AGENT} in {@code DetectorFeeds}, which is the claim
 * that attaching the agent and writing nothing is enough to reach them. It was not: every record
 * path on both resolved through a registry that only the public {@code register*} methods
 * populated, and no hook called one, so both iterated an empty map and could never report in
 * either direction (#436). Each case below therefore goes through the hook exactly as woven code
 * would, records nothing by hand, and asks the detector for its report.
 *
 * <p>Both halves are here on purpose. A detector reachable without registration is worth nothing
 * if it reaches every latch and every queue alike: the counts it infers have to separate misuse
 * from ordinary use of the same type through the same call sites.
 */
class AgentConcurrencyUtilHooksTest {

    private static void installContext() {
        AsyncTestContext.install(
                new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build()));
    }

    // --- Kotlin runBlocking (#1007) -------------------------------------------------------------

    /** Calls the runBlocking hook on {@code thread}, as woven code running there would, with a run installed. */
    private static BlockingOnNonBlockingThreadDetector.Report runBlockingEnteredOn(
            java.util.function.Function<Runnable, Thread> thread) throws InterruptedException {
        AsyncTestContext context = new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        Thread t = thread.apply(() -> {
            AsyncTestContext.install(context);
            try {
                AgentConcurrencyUtilHooks.runBlockingEntered();
            } finally {
                AsyncTestContext.uninstall();
            }
        });
        t.start();
        t.join();
        AsyncTestContext.install(context);
        try {
            return AsyncTestContext.blockingOnNonBlockingThreadDetector().analyze();
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a runBlocking entered on a coroutine worker reaches the detector through the hook alone (#1007)")
    void runBlockingOnACoroutineWorkerIsReachedThroughTheHookAlone() throws InterruptedException {
        BlockingOnNonBlockingThreadDetector.Report report = runBlockingEnteredOn(
                task -> new CoroutineScheduler.Worker(task, CoroutineScheduler.WorkerState.BLOCKING));
        assertTrue(report.hasIssues() && report.toString().contains("runBlocking"), report.toString());
    }

    @Test
    @DisplayName("a runBlocking entered inside a coroutine body on an ordinary thread is reported through the hook (#1007)")
    void runBlockingInsideACoroutineBodyIsReachedThroughTheHookAlone() throws InterruptedException {
        BlockingOnNonBlockingThreadDetector.Report report = runBlockingEnteredOn(
                task -> new Thread(() -> kotlinx.coroutines.DispatchedTask.run(task)));
        assertTrue(report.hasIssues() && report.toString().contains("inside a coroutine"), report.toString());
    }

    @Test
    @DisplayName("a runBlocking entered on an ordinary thread is not reported (#1007)")
    void runBlockingOnAnOrdinaryThreadIsNotReported() throws InterruptedException {
        BlockingOnNonBlockingThreadDetector.Report report = runBlockingEnteredOn(Thread::new);
        assertFalse(report.hasIssues(), report.toString());
        AgentConcurrencyUtilHooks.runBlockingEntered(); // no run on this thread: does nothing
    }

    // --- CountDownLatch ---------------------------------------------------------------------

    @Test
    @DisplayName("a latch counted down past its count is reported with no registerLatch call")
    void extraCountDownsAreReachedThroughTheHookAlone() throws InterruptedException {
        installContext();
        try {
            LatchMisuseDetector detector = AsyncTestContext.latchMisuseDetector();
            CountDownLatch overCounted = new CountDownLatch(2);

            AgentConcurrencyUtilHooks.countDown(overCounted);
            AgentConcurrencyUtilHooks.countDown(overCounted);
            AgentConcurrencyUtilHooks.countDown(overCounted);
            assertTrue(AgentConcurrencyUtilHooks.await(overCounted, 1, TimeUnit.SECONDS),
                    "the hook must return what the latch returned, and this one reached zero");

            LatchMisuseDetector.LatchMisuseReport report = detector.analyze();
            assertTrue(report.hasIssues(),
                    "three countDown() calls on a latch of two is the extraCountDowns condition; "
                            + "the agent is the only feed here, so a silent report means the "
                            + "hooks never registered the latch. Report: " + report);
            assertEquals(1, report.extraCountDowns.size(),
                    "one latch, one finding; got " + report.extraCountDowns);
            assertTrue(report.missingCountDowns.isEmpty(),
                    "the latch did reach zero, so nothing is missing; got "
                            + report.missingCountDowns);
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a latch of one counted down from two places stays silent (#1767)")
    void aLatchOfOneCountedDownTwiceStaysSilent() throws InterruptedException {
        installContext();
        try {
            CountDownLatch done = new CountDownLatch(1);
            try {
                AgentConcurrencyUtilHooks.countDown(done); // the success path
            } finally {
                AgentConcurrencyUtilHooks.countDown(done); // the safety net
            }
            AgentConcurrencyUtilHooks.await(done);

            LatchMisuseDetector.LatchMisuseReport report = AsyncTestContext.latchMisuseDetector().analyze();
            assertFalse(report.hasIssues(), report.toString());
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    /** Counts {@code latch} down in each run of a task a pool, or a {@code Timer}, runs over and over, for a while. */
    private static void countDownInEveryRun(CountDownLatch latch, boolean onATimer) throws InterruptedException {
        CountDownLatch enough = new CountDownLatch(8);
        Timer timer = new Timer(true);
        ScheduledExecutorService pool = Executors.newScheduledThreadPool(2);
        try {
            if (onATimer) {
                AgentConcurrencyUtilHooks.timerSchedule(timer, new TimerTask() {
                    @Override
                    public void run() {
                        AgentConcurrencyUtilHooks.timerTaskStarting(this);
                        AgentConcurrencyUtilHooks.countDown(latch);
                        enough.countDown();
                        AgentConcurrencyUtilHooks.timerTaskEnded(this);
                    }
                }, 0, 1);
            } else {
                AgentConcurrencyUtilHooks.scheduleAtFixedRate(pool, () -> {
                    AgentConcurrencyUtilHooks.countDown(latch);
                    enough.countDown();
                }, 0, 1, TimeUnit.MILLISECONDS);
            }
            assertTrue(enough.await(10, TimeUnit.SECONDS), "it ran eight times");
        } finally {
            timer.cancel();
            pool.shutdownNow();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    @Test
    @DisplayName("a latch that waits for the first few runs of a periodic task is not counted down too often (#2290)")
    void aLatchForTheFirstRunsStaysSilent() throws InterruptedException {
        for (boolean onATimer : new boolean[] {false, true}) {
            installContext();
            try {
                countDownInEveryRun(new CountDownLatch(3), onATimer);
                LatchMisuseDetector.LatchMisuseReport report = AsyncTestContext.latchMisuseDetector().analyze();
                assertFalse(report.hasIssues(), report.toString());
                CountDownLatch overCounted = new CountDownLatch(2);
                for (int i = 0; i < 3; i++) {
                    AgentConcurrencyUtilHooks.countDown(overCounted);
                }
                assertTrue(AsyncTestContext.latchMisuseDetector().analyze().hasIssues(), "this is no run of one");
            } finally {
                AsyncTestContext.uninstall();
            }
        }
    }

    /** Runs {@code body} at least {@code 8 * tasks} times in as many periodic tasks. */
    private static void runPeriodically(int tasks, Runnable body) throws InterruptedException {
        CountDownLatch enough = new CountDownLatch(8 * tasks);
        ScheduledExecutorService pool = Executors.newScheduledThreadPool(tasks);
        TelemetryRegistry.start(); // as the agent does: somebody has to take out what the tasks put in
        try {
            for (int i = 0; i < tasks; i++) {
                AgentConcurrencyUtilHooks.scheduleAtFixedRate(pool, () -> {
                    body.run();
                    enough.countDown();
                }, 0, 100, TimeUnit.MICROSECONDS);
            }
            assertTrue(enough.await(10, TimeUnit.SECONDS), "it ran");
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(10, TimeUnit.SECONDS);
            TelemetryRegistry.stop();
        }
    }

    @Test
    @DisplayName("a periodic run that counts a latch down too often itself is reported (#2290)")
    void aLatchOfTheRunsOwnIsJudged() throws InterruptedException {
        installContext();
        try {
            runPeriodically(1, () -> {
                CountDownLatch own = new CountDownLatch(2);
                for (int i = 0; i < 4; i++) {
                    AgentConcurrencyUtilHooks.countDown(own);
                }
            });
            assertTrue(AsyncTestContext.latchMisuseDetector().analyze().hasIssues(), "twice as often as it says");
        } finally {
            AsyncTestContext.uninstall();
        }
        installContext();
        try {
            CountDownLatch shared = new CountDownLatch(3);
            runPeriodically(1, () -> {
                for (int i = 0; i < 4; i++) {
                    AgentConcurrencyUtilHooks.countDown(shared);
                }
            });
            assertTrue(AsyncTestContext.latchMisuseDetector().analyze().hasIssues(), "the first run went too far");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("periodic tasks that share a latch for their first runs are no misuse, two in each run neither (#2290)")
    void periodicTasksThatShareALatchStaySilent() throws InterruptedException {
        installContext();
        try {
            for (int round = 0; round < 100; round++) {
                CountDownLatch shared = new CountDownLatch(5);
                runPeriodically(4, () -> AgentConcurrencyUtilHooks.countDown(shared));
            }
            CountDownLatch twice = new CountDownLatch(4);
            runPeriodically(1, () -> {
                AgentConcurrencyUtilHooks.countDown(twice);
                AgentConcurrencyUtilHooks.countDown(twice);
            });
            CountDownLatch uneven = new CountDownLatch(10); // zero comes in the middle of the fourth run
            CountDownLatchDetector counts = AsyncTestContext.countDownLatchDetector();
            counts.registerLatch(uneven, "uneven", 10);
            runPeriodically(1, () -> {
                for (int i = 0; i < 3; i++) {
                    AgentConcurrencyUtilHooks.countDown(uneven);
                }
            });
            LatchMisuseDetector.LatchMisuseReport report = AsyncTestContext.latchMisuseDetector().analyze();
            assertFalse(report.hasIssues(), report.toString());
            assertFalse(counts.analyze().hasIssues(), counts.analyze().toString());
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a latch awaited but never counted down to zero is reported as missing countdowns")
    void missingCountDownsAreReachedThroughTheHookAlone() throws InterruptedException {
        installContext();
        try {
            LatchMisuseDetector detector = AsyncTestContext.latchMisuseDetector();
            CountDownLatch neverReached = new CountDownLatch(2);

            AgentConcurrencyUtilHooks.countDown(neverReached);
            assertFalse(AgentConcurrencyUtilHooks.await(neverReached, 1, TimeUnit.MILLISECONDS),
                    "one countDown of two leaves the latch above zero, so the timed await fails");

            LatchMisuseDetector.LatchMisuseReport report = detector.analyze();
            assertEquals(1, report.missingCountDowns.size(),
                    "the initial count has to be inferred as two for this to be a finding; got "
                            + report);
            assertTrue(report.extraCountDowns.isEmpty(),
                    "one countDown of two is not an extra one; got " + report.extraCountDowns);
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a latch counted down exactly as often as it was created for stays silent")
    void aCorrectlyUsedLatchStaysSilent() throws InterruptedException {
        installContext();
        try {
            LatchMisuseDetector detector = AsyncTestContext.latchMisuseDetector();
            CountDownLatch correct = new CountDownLatch(2);

            AgentConcurrencyUtilHooks.countDown(correct);
            AgentConcurrencyUtilHooks.countDown(correct);
            AgentConcurrencyUtilHooks.await(correct);

            LatchMisuseDetector.LatchMisuseReport report = detector.analyze();
            assertFalse(report.hasIssues(),
                    "two of two is neither missing nor extra. The hook path reaches every latch "
                            + "the woven code touches, so a finding here would fire on correct "
                            + "coordination everywhere. Report: " + report);
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    // --- BlockingQueue ----------------------------------------------------------------------

    @Test
    @DisplayName("a queue filled to its capacity is reported with no registerQueue call")
    void saturationIsReachedThroughTheHookAlone() throws InterruptedException {
        installContext();
        try {
            BlockingQueueDetector detector = AsyncTestContext.blockingQueueDetector();
            BlockingQueue<Object> full = new ArrayBlockingQueue<>(2);

            AgentConcurrencyUtilHooks.put(full, "a");
            assertTrue(AgentConcurrencyUtilHooks.offer(full, "b"), "the second element still fits");
            assertFalse(AgentConcurrencyUtilHooks.offer(full, "c"),
                    "the third does not, and the hook must return the false the caller discards");

            BlockingQueueDetector.BlockingQueueReport report = detector.analyze();
            assertTrue(report.hasIssues(),
                    "a queue observed at 2 of 2 is saturated, and the capacity has to be inferred "
                            + "from the queue for that comparison to exist at all. Report: "
                            + report);
            assertTrue(report.toString().contains("2/2"),
                    "the finding must name the peak against the inferred capacity; got " + report);
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a queue drained as fast as it fills stays silent")
    void aQueueThatKeepsUpStaysSilent() throws InterruptedException {
        installContext();
        try {
            BlockingQueueDetector detector = AsyncTestContext.blockingQueueDetector();
            BlockingQueue<Object> keepingUp = new ArrayBlockingQueue<>(4);

            for (int i = 0; i < 8; i++) {
                AgentConcurrencyUtilHooks.put(keepingUp, i);
                assertEquals(i, AgentConcurrencyUtilHooks.poll(keepingUp),
                        "poll must return what put stored");
            }

            BlockingQueueDetector.BlockingQueueReport report = detector.analyze();
            assertFalse(report.hasIssues(),
                    "the peak never leaves one of four. Every substituted call site the saturated "
                            + "queue went through, this one went through too. Report: " + report);
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("an unbounded queue is never read as saturated, however deep it gets")
    void anUnboundedQueueHasNoCapacityToSaturate() throws InterruptedException {
        installContext();
        try {
            BlockingQueueDetector detector = AsyncTestContext.blockingQueueDetector();
            BlockingQueue<Object> unbounded = new LinkedBlockingQueue<>();

            for (int i = 0; i < 64; i++) {
                AgentConcurrencyUtilHooks.put(unbounded, i);
            }

            BlockingQueueDetector.BlockingQueueReport report = detector.analyze();
            assertFalse(report.hasIssues(),
                    "remainingCapacity() is Integer.MAX_VALUE here, which is the absence of a "
                            + "bound rather than a very large one. Saturation against a bound that "
                            + "does not exist is the false positive this inference could invent. "
                            + "Report: " + report);
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    // --- The contract every hook owes its call site -------------------------------------------

    @Test
    @DisplayName("a rejected offer whose result was popped is reported through the hooks alone")
    void aDroppedOfferIsReachedThroughTheHooksAlone() {
        installContext();
        try {
            BlockingQueueDetector detector = AsyncTestContext.blockingQueueDetector();
            // No capacity to saturate and no consumer waiting: the offer is rejected, and the
            // only thing that can make this a finding is the fact that nobody read the false.
            BlockingQueue<Object> handoff = new SynchronousQueue<>();

            boolean added = AgentConcurrencyUtilHooks.offer(handoff, "dropped");
            // What the weaver substitutes for the POP after that offer, and for nothing else.
            AgentConcurrencyUtilHooks.offerResultDiscarded(added);

            assertFalse(added, "the handoff has no taker, so the offer is rejected");
            BlockingQueueDetector.BlockingQueueReport report = detector.analyze();
            assertTrue(report.hasIssues(),
                    "a rejected offer whose boolean was popped is an element dropped, which is "
                            + "the one rejected offer that is a finding (#454). Report: " + report);
            assertTrue(report.toString().contains("discarded the result"),
                    "the finding must say the result was discarded; got " + report);
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("the same rejected offer with its result read stays a count")
    void aCheckedRejectionStaysSilentThroughTheHooks() {
        installContext();
        try {
            BlockingQueueDetector detector = AsyncTestContext.blockingQueueDetector();
            BlockingQueue<Object> handoff = new SynchronousQueue<>();

            assertFalse(AgentConcurrencyUtilHooks.offer(handoff, "checked"),
                    "rejected here too; the difference is that this test read the false");

            BlockingQueueDetector.BlockingQueueReport report = detector.analyze();
            assertFalse(report.hasIssues(),
                    "a false the caller branched on is backpressure working, not a finding; "
                            + "got " + report);
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("every hook performs the operation it replaced with no context installed")
    void hooksDelegateOutsideAnAsyncTest() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        AgentConcurrencyUtilHooks.countDown(latch);
        assertEquals(0L, latch.getCount(), "countDown must have counted down");
        assertTrue(AgentConcurrencyUtilHooks.await(latch, 1, TimeUnit.SECONDS),
                "the latch is at zero, so the timed await returns true");
        // The untimed overload too: it looks up its detector after the await, and woven code runs
        // where there is no context to find. A hook that dereferenced that null would throw
        // inside somebody's production call site.
        AgentConcurrencyUtilHooks.await(latch);

        BlockingQueue<Object> queue = new ArrayBlockingQueue<>(1);
        AgentConcurrencyUtilHooks.put(queue, "q");
        assertFalse(AgentConcurrencyUtilHooks.offer(queue, "r"), "the queue is full");
        // Stands in for a POP: with no context there is nothing to record, and nothing to throw.
        AgentConcurrencyUtilHooks.offerResultDiscarded(false);
        assertEquals("q", AgentConcurrencyUtilHooks.poll(queue), "poll returns the head");
        assertNull(AgentConcurrencyUtilHooks.poll(queue), "and null once it is empty");

        // take and drainTo (#664): each performs the operation, whatever it publishes.
        AgentConcurrencyUtilHooks.put(queue, "t");
        assertEquals("t", AgentConcurrencyUtilHooks.take(queue), "take returns the head");
        AgentConcurrencyUtilHooks.put(queue, "d");
        List<Object> drained = new ArrayList<>();
        assertEquals(1, AgentConcurrencyUtilHooks.drainTo(queue, drained), "drainTo moves the element");
        assertEquals(List.of("d"), drained);
        AgentConcurrencyUtilHooks.put(queue, "m");
        assertEquals(0, AgentConcurrencyUtilHooks.drainTo(queue, drained, 0), "maxElements 0 moves nothing");
        assertEquals(1, AgentConcurrencyUtilHooks.drainTo(queue, drained, 1), "maxElements 1 moves one");
        assertEquals(List.of("d", "m"), drained);
    }

    /** A queue of the program's own, which looks at what it drains into, as a caller of its own target may. */
    private static final class LooksAtItsTarget extends LinkedBlockingQueue<Object> {
        private static final long serialVersionUID = 1L;

        @Override
        public int drainTo(Collection<? super Object> target) {
            assertEquals(List.of("there already"), List.copyOf(target), "the target as the caller left it");
            int moved = super.drainTo(target);
            assertEquals(1 + moved, target.size());
            return moved;
        }
    }

    /** A list that cannot be walked. */
    private static final class CannotBeWalked extends ArrayList<Object> {
        private static final long serialVersionUID = 1L;

        @Override
        public ListIterator<Object> listIterator(int index) {
            throw new UnsupportedOperationException();
        }
    }

    @Test
    @DisplayName("a drain moves the elements whatever the target is, and shows the queue the target it was given")
    void aDrainMovesTheElementsWhateverTheTargetIs() {
        installContext();
        try {
            BlockingQueue<Object> looks = new LooksAtItsTarget();
            looks.add("moved");
            Collection<Object> target = new ArrayDeque<>(List.of("there already"));
            assertEquals(1, AgentConcurrencyUtilHooks.drainTo(looks, target));
            assertEquals(List.of("there already", "moved"), List.copyOf(target));

            BlockingQueue<Object> queue = new ArrayBlockingQueue<>(1);
            queue.add("moved");
            List<Object> unwalkable = new CannotBeWalked();
            assertEquals(1, AgentConcurrencyUtilHooks.drainTo(queue, unwalkable), "a target nobody can walk is the program's business");
            assertEquals("moved", unwalkable.get(0));
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("an await's answer is passed on to the jump that tests it, whichever latch detectors the run has")
    void aTestedAwaitAnswerIsPassedOn() throws Exception {
        for (AsyncTestConfig.Builder builder : List.of(AsyncTestConfig.builder(),
                AsyncTestConfig.builder().detectLatchMisuse(true), AsyncTestConfig.builder().detectCountDownLatchIssues(true))) {
            AsyncTestContext.install(new AsyncTestContext(builder.build()));
            try {
                CountDownLatch latch = new CountDownLatch(1);
                assertFalse(AgentConcurrencyUtilHooks.awaitResultTested(
                        AgentConcurrencyUtilHooks.await(latch, 1, TimeUnit.MILLISECONDS)), "it timed out");
                AgentConcurrencyUtilHooks.await(latch, 1, TimeUnit.MILLISECONDS);
                assertTrue(AgentConcurrencyUtilHooks.awaitResultTested(true), "another await, which reached zero");
            } finally {
                AsyncTestContext.uninstall();
            }
        }
    }

    /** {@return whether the run reports} what this thread does around what {@code between} does on another. */
    private static boolean updateReported(Runnable before, Runnable between, Runnable after) throws InterruptedException {
        installContext();
        AsyncTestContext context = AsyncTestContext.agentContext();
        try {
            before.run();
            Thread other = new Thread(() -> {
                AsyncTestContext.install(context);
                try {
                    between.run();
                } finally {
                    AsyncTestContext.uninstall();
                }
            });
            other.start();
            other.join();
            after.run();
            return AsyncTestContext.atomicNonAtomicUpdateDetector().analyze().hasIssues();
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("an update through a field updater is judged by the field it names, and one that names none is not judged")
    void anUpdaterIsJudgedByTheFieldItNames() throws InterruptedException {
        Object owner = new Object();
        for (Map.Entry<Object, String> slot : List.<Map.Entry<Object, String>>of(new SimpleEntry<>(owner, "Quota.used"),
                new SimpleEntry<>(owner, null), new SimpleEntry<>(owner, ""), new SimpleEntry<>(null, "Quota.used"))) {
            Object receiver = slot.getKey();
            String field = slot.getValue();
            boolean named = receiver != null && "Quota.used".equals(field);
            Runnable read = () -> AgentConcurrencyUtilHooks.updaterRead(receiver, field);
            Runnable increment = () -> AgentConcurrencyUtilHooks.updaterIncremented(receiver, field);
            Runnable readThenStore = () -> {
                read.run();
                AgentConcurrencyUtilHooks.updaterStored(receiver, field);
            };
            assertEquals(named, updateReported(read, increment, increment), "a limit checked, then an increment: " + slot);
            assertEquals(named, updateReported(read, readThenStore,
                    () -> AgentConcurrencyUtilHooks.updaterStored(receiver, field)), "two increments by read and store: " + slot);
            assertFalse(updateReported(read, increment, () -> {
                AgentConcurrencyUtilHooks.updaterSwapped(receiver, field);
                increment.run();
            }), "the swap in between used the value read: " + slot);
        }
    }

    @Test
    @DisplayName("a reference stored from what was read is a lost update when two threads do it, unless it is a status")
    void aReferenceStoredFromAReadIsJudged() throws InterruptedException {
        for (Object stored : List.of("built from the one before", Boolean.TRUE, TimeUnit.DAYS)) {
            Object reference = new Object();
            Runnable read = () -> AgentConcurrencyUtilHooks.atomicRead(reference);
            Runnable store = () -> AgentConcurrencyUtilHooks.atomicReferenceStored(reference, stored);
            assertEquals(stored instanceof String, updateReported(read, () -> {
                read.run();
                store.run();
            }, store), "stored " + stored);
        }
    }

    @Test
    @DisplayName("every queue hook registers its receiver, including the overloads added later")
    void everyQueueHookRegistersItsReceiver() throws Exception {
        List<Method> queueHooks = Arrays.stream(AgentConcurrencyUtilHooks.class.getMethods())
                .filter(m -> Modifier.isStatic(m.getModifiers()))
                .filter(m -> m.getParameterCount() > 0)
                .filter(m -> m.getParameterTypes()[0] == BlockingQueue.class)
                // A super call inside a queue class (#2229): the call that led there registered the queue.
                .filter(m -> !m.getName().startsWith("superQueue"))
                .sorted(Comparator.comparing(Method::toString))
                .toList();
        // Nine since #1278 added pollUnchecked, the poll whose result the call site uses untested.
        assertEquals(9, queueHooks.size(),
                "the weaver's BlockingQueue entries and this class's hooks are one list; if that "
                        + "count moved, the new hook belongs in this gate too. Found: " + queueHooks);

        installContext();
        try {
            BlockingQueueDetector detector = AsyncTestContext.blockingQueueDetector();
            for (Method hook : queueHooks) {
                BlockingQueue<Object> fresh = new ArrayBlockingQueue<>(4);
                // One element already there, so take() returns instead of blocking the gate.
                fresh.add("seed");
                long before = unnamedQueues(detector.analyze().toString());
                hook.invoke(null, argumentsFor(hook, fresh));

                assertEquals(before + 1, unnamedQueues(detector.analyze().toString()),
                        hook.getName() + Arrays.toString(hook.getParameterTypes())
                                + " left its receiver unregistered, so this queue is invisible to "
                                + "every later call on it. An overload that records without "
                                + "registering is silent in exactly the way an unwoven one is");
            }
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    /** {@return how many distinct unnamed queues, labelled {@code queue@n}, a report names} */
    private static long unnamedQueues(String report) {
        return java.util.regex.Pattern.compile("queue@\\d+").matcher(report).results()
                .map(java.util.regex.MatchResult::group).distinct().count();
    }

    /**
     * The arguments a queue hook needs after its receiver.
     *
     * <p>Deliberately shaped by parameter type rather than by method name, so that an overload
     * added tomorrow is exercised by this gate without being named in it.
     *
     * @param hook  the hook to call
     * @param queue the receiver
     */
    private static Object[] argumentsFor(Method hook, BlockingQueue<Object> queue) {
        Class<?>[] types = hook.getParameterTypes();
        Object[] arguments = new Object[types.length];
        arguments[0] = queue;
        for (int i = 1; i < types.length; i++) {
            if (types[i] == long.class) {
                arguments[i] = 1L;
            } else if (types[i] == int.class) {
                arguments[i] = 1;
            } else if (types[i] == Collection.class) {
                arguments[i] = new ArrayList<>();
            } else if (types[i] == TimeUnit.class) {
                arguments[i] = TimeUnit.MILLISECONDS;
            } else {
                arguments[i] = "element";
            }
        }
        return arguments;
    }
}