package se.deversity.asynctest;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The hooks a woven {@code Timer.schedule} and a woven {@code TimerTask.run()} call (#1351): a task
 * the scheduler's run handed to a timer runs, on the timer thread, inside that run, every time for a
 * periodic task, and the thread leaves the run when the task returns. A {@code run()} called
 * anywhere but a timer thread is not a scheduled run and changes nothing.
 */
class TimerTaskHooksTest {

    private final Timer timer = new Timer("timer-hooks", true);

    @AfterEach
    void stop() {
        timer.cancel();
        AsyncTestContext.uninstall();
    }

    /** A task bracketed as the weaver brackets one, noting the run its thread worked for. */
    private static final class Noting extends TimerTask {
        // The timer thread appends while the test reads, and a periodic run in progress outlives
        // cancel(), so the lists must tolerate both at once.
        final List<@Nullable AsyncTestContext> during = new CopyOnWriteArrayList<>();
        final List<@Nullable AsyncTestContext> after = new CopyOnWriteArrayList<>();
        final CountDownLatch runs;

        Noting(int runs) {
            this.runs = new CountDownLatch(runs);
        }

        @Override
        public void run() {
            AgentConcurrencyUtilHooks.timerTaskStarting(this);
            during.add(AsyncTestContext.agentContext());
            AgentConcurrencyUtilHooks.timerTaskEnded(this);
            after.add(AsyncTestContext.agentContext());
            runs.countDown();
        }
    }

    private static AsyncTestContext installed() {
        AsyncTestContext context = new AsyncTestContext(AsyncTestConfig.builder().build());
        context.markInvocationStart();
        AsyncTestContext.install(context);
        return context;
    }

    @Test
    void aScheduledTaskRunsInsideTheSchedulersRunAndLeavesItAfter() throws InterruptedException {
        AsyncTestContext context = installed();
        Noting task = new Noting(1);
        AgentConcurrencyUtilHooks.timerSchedule(timer, task, 0L);
        assertTrue(task.runs.await(10, TimeUnit.SECONDS), "the timer ran the task");

        assertSame(context, task.during.get(0), "the timer thread worked for the scheduler's run");
        assertNull(task.after.get(0), "and left it when the task returned");
    }

    @Test
    void aPeriodicTaskRunsInsideTheRunEveryTime() throws InterruptedException {
        AsyncTestContext context = installed();
        Noting task = new Noting(3);
        AgentConcurrencyUtilHooks.timerScheduleAtFixedRate(timer, task, 0L, 1L);
        assertTrue(task.runs.await(10, TimeUnit.SECONDS), "the timer ran the task three times");
        task.cancel();

        assertEquals(List.of(context, context, context), new ArrayList<>(task.during).subList(0, 3));
    }

    @Test
    void aTaskScheduledForADateRunsInsideTheRun() throws InterruptedException {
        AsyncTestContext context = installed();
        Date now = new Date();
        Map<String, Consumer<TimerTask>> forms = Map.of(
                "schedule(task, Date)", task -> AgentConcurrencyUtilHooks.timerSchedule(timer, task, now),
                "schedule(task, Date, long)", task -> AgentConcurrencyUtilHooks.timerSchedule(timer, task, now, 1L),
                "scheduleAtFixedRate(task, Date, long)",
                task -> AgentConcurrencyUtilHooks.timerScheduleAtFixedRate(timer, task, now, 1L));
        for (Map.Entry<String, Consumer<TimerTask>> form : forms.entrySet()) {
            boolean periodic = form.getKey().endsWith("long)");
            Noting task = new Noting(periodic ? 2 : 1);
            form.getValue().accept(task);
            assertTrue(task.runs.await(10, TimeUnit.SECONDS), form.getKey() + " ran the task, a periodic one again");
            task.cancel();
            assertSame(context, task.during.get(0), form.getKey());
            assertSame(context, task.during.get(task.during.size() - 1), form.getKey());
            assertNull(task.after.get(0), form.getKey());
        }
    }

    @Test
    void aRunCalledOffATimerThreadChangesNothing() {
        AsyncTestContext context = installed();
        Noting task = new Noting(1);
        AgentConcurrencyUtilHooks.timerSchedule(timer, task, 60_000L);
        task.run();

        assertSame(context, task.during.get(0), "the caller's own run, untouched");
        assertSame(context, task.after.get(0), "and still the caller's after the end hook");
        task.cancel();
    }

    /** {@return whether {@code LATCH_MISUSE} and {@code COUNTDOWN_LATCH} report} a latch of two that each run counts down {@code times} */
    private List<Boolean> reportedOnALatchOfTwo(int times, boolean periodic) throws InterruptedException {
        return reportedOnALatchOfTwo(times, periodic, 1);
    }

    /** As above, of {@code tasks} tasks. */
    private List<Boolean> reportedOnALatchOfTwo(int times, boolean periodic, int tasks) throws InterruptedException {
        AsyncTestContext context = new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        context.markInvocationStart();
        AsyncTestContext.install(context);
        CountDownLatch latch = new CountDownLatch(2);
        AsyncTestContext.currentCountDownLatchDetector().registerLatch(latch, "latch", 2);
        CountDownLatch runs = new CountDownLatch(periodic ? 3 : tasks);
        class Counting extends TimerTask {
            @Override
            public void run() {
                AgentConcurrencyUtilHooks.timerTaskStarting(this);
                for (int i = 0; i < times; i++) {
                    AgentConcurrencyUtilHooks.countDown(latch);
                }
                AgentConcurrencyUtilHooks.timerTaskEnded(this);
                runs.countDown();
            }
        }
        List<TimerTask> scheduled = new ArrayList<>();
        for (int i = 0; i < tasks; i++) {
            TimerTask task = new Counting();
            scheduled.add(task);
            if (periodic) {
                AgentConcurrencyUtilHooks.timerSchedule(timer, task, 0L, 1L);
            } else {
                AgentConcurrencyUtilHooks.timerSchedule(timer, task, 0L);
            }
        }
        assertTrue(runs.await(10, TimeUnit.SECONDS), "the timer ran the task");
        scheduled.forEach(TimerTask::cancel);
        assertEquals(0, latch.getCount());
        List<Boolean> reported = List.of(AsyncTestContext.currentLatchMisuseDetector().analyze().hasIssues(),
                AsyncTestContext.currentCountDownLatchDetector().analyze().hasIssues());
        AsyncTestContext.uninstall();
        return reported;
    }

    @Test
    void aLatchCountedDownInEveryRunIsNoMisuseUnlessOneRunCountsTooOften() throws InterruptedException {
        assertEquals(List.of(false, false), reportedOnALatchOfTwo(1, true), "each run once");
        assertEquals(List.of(false, false), reportedOnALatchOfTwo(2, true), "each run twice");
        assertEquals(List.of(true, true), reportedOnALatchOfTwo(3, true), "each run three times");
        assertEquals(List.of(false, false), reportedOnALatchOfTwo(2, false), "one run twice");
        assertEquals(List.of(true, true), reportedOnALatchOfTwo(3, false), "one run three times");
        assertEquals(List.of(true, true), reportedOnALatchOfTwo(2, false, 2), "two tasks that run once, twice each");
    }

    @Test
    void aTaskIsKnownByWhichItIsAndNotAskedForItsHash() throws InterruptedException {
        AsyncTestContext context = installed();
        class Unhashable extends TimerTask {
            final CountDownLatch ran = new CountDownLatch(1);
            volatile @Nullable AsyncTestContext during;

            @Override
            public void run() {
                AgentConcurrencyUtilHooks.timerTaskStarting(this);
                AgentConcurrencyUtilHooks.countDown(new CountDownLatch(1));
                during = AsyncTestContext.agentContext();
                AgentConcurrencyUtilHooks.timerTaskEnded(this);
                ran.countDown();
            }

            @Override
            public int hashCode() {
                throw new UnsupportedOperationException("not asked by the program");
            }

            @Override
            public boolean equals(Object other) {
                throw new UnsupportedOperationException("not asked by the program");
            }
        }
        Unhashable task = new Unhashable();
        AgentConcurrencyUtilHooks.timerSchedule(timer, task, 0L);
        assertTrue(task.ran.await(10, TimeUnit.SECONDS), "the timer ran the task");
        assertSame(context, task.during);
    }

    @Test
    void anUnscheduledTaskOnATimerThreadIsNotAttributed() throws InterruptedException {
        installed();
        Noting task = new Noting(1);
        timer.schedule(task, 0L);
        assertTrue(task.runs.await(10, TimeUnit.SECONDS));

        assertNull(task.during.get(0), "no woven schedule recorded it, so no run claims the thread");
    }
}
