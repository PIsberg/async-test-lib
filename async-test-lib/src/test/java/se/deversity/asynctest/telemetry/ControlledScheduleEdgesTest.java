package se.deversity.asynctest.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * What {@link ControlledSchedule} does with a call that is not a worker's own scheduling point: one from another
 * thread, from inside the schedule's own code, from a worker the schedule let go, or from one whose round just closed.
 *
 * <p>Each has to go straight through. One that took a step would move every later decision, and one that waited for a
 * turn nobody grants would hang the round, so these are pinned before the class is changed (#2337).
 */
@Timeout(60)
class ControlledScheduleEdgesTest {

    private final List<ControlledSchedule> opened = new ArrayList<>();

    private ControlledSchedule open(int workers) {
        ControlledSchedule schedule = ControlledSchedule.open(workers, 7L);
        opened.add(schedule);
        return schedule;
    }

    @AfterEach
    void closeAll() {
        opened.forEach(ControlledSchedule::leave);
        opened.forEach(ControlledSchedule::close);
    }

    @Test
    @DisplayName("a round without workers, or without a depth, is refused")
    void refusals() {
        assertEquals("workers must be positive, was 0",
                assertThrows(IllegalArgumentException.class, () -> ControlledSchedule.open(0, 7L)).getMessage());
        assertEquals("depth must be positive, was 0",
                assertThrows(IllegalArgumentException.class, () -> ControlledSchedule.open(1, 7L, 0)).getMessage());
    }

    @Test
    @DisplayName("a call from a thread that is no worker takes no step and holds nothing")
    void aThreadOutsideTheRound() {
        ControlledSchedule schedule = open(1);

        everyCallGoesStraightThrough();

        assertEquals(0, schedule.summary().steps());
    }

    @Test
    @DisplayName("a call from inside the schedule's own code, through a lock that is itself woven, is no step")
    void aCallFromInsideTheSchedule() {
        ControlledSchedule schedule = open(1);
        int[] asked = {0};
        ReentrantLock woven = new ReentrantLock() {
            private static final long serialVersionUID = 1L;

            @Override
            public boolean isHeldByCurrentThread() {
                if (asked[0]++ == 0) {
                    everyCallGoesStraightThrough();
                }
                return super.isHeldByCurrentThread();
            }
        };
        schedule.enter(0);
        ControlledSchedule.acquiring(woven);
        woven.lock();
        ControlledSchedule.acquired(woven);
        long before = schedule.summary().steps();

        ControlledSchedule.point();

        assertTrue(asked[0] > 0, "the schedule asks the lock at every step whether it is still held");
        assertEquals(before + 1, schedule.summary().steps(), "the point itself, and none of the calls made inside it");
        woven.unlock();
    }

    @Test
    @DisplayName("a worker let go because the thread it joins is blocked makes its later calls freely")
    void aWorkerLetGo() throws InterruptedException {
        ControlledSchedule schedule = open(1);
        CountDownLatch letChildEnd = new CountDownLatch(1);
        schedule.enter(0);
        Thread child = new Thread(() -> {
            ControlledSchedule.point();
            await(letChildEnd);
            schedule.leave();
        }, "blocked-child");
        ControlledSchedule.starting(child);
        child.start();
        ControlledSchedule.joining(child);
        long steps = schedule.summary().steps();

        ControlledSchedule.point();
        assertFalse(ControlledSchedule.stepOutside());
        ControlledSchedule.rejoin();
        assertNull(ControlledSchedule.submitting());
        ControlledSchedule.starting(new Thread(() -> { }));
        ControlledSchedule.acquireAbandoned(new Object());

        assertEquals(steps, schedule.summary().steps());
        assertEquals(1, schedule.summary().escapes(), "the child's, which is why the seed no longer replays");
        letChildEnd.countDown();
        child.join();
    }

    /** What a worker can be doing when its round closes. */
    enum Call {
        POINT(ControlledSchedule::point),
        STEP_OUTSIDE(() -> {
            ControlledSchedule.stepOutside();
            ControlledSchedule.rejoin();
        }),
        STARTING(() -> ControlledSchedule.starting(new Thread(() -> { }))),
        SUBMITTING(() -> {
            Object adoption = ControlledSchedule.submitting();
            assertNotNull(adoption, "the task is still handed over");
            assertSame(adoption, ControlledSchedule.taskStarting(adoption), "and still runs");
            ControlledSchedule.taskEnded(adoption);
            ControlledSchedule.taskAbandoned(adoption);
        });

        private final Runnable body;

        Call(Runnable body) {
            this.body = body;
        }
    }

    @Test
    @DisplayName("a call that is already on its way in when the round closes returns")
    void closedUnderACall() throws InterruptedException {
        for (Call call : Call.values()) {
            ControlledSchedule schedule = open(2);
            closeWhileACallIsOnItsWay(schedule, () -> schedule.enter(1), call.body);
        }
    }

    @Test
    @DisplayName("so does the return of a worker that had stepped outside")
    void closedUnderAReturn() throws InterruptedException {
        ControlledSchedule schedule = open(2);
        closeWhileACallIsOnItsWay(schedule, () -> {
            schedule.enter(1);
            assertTrue(ControlledSchedule.stepOutside());
        }, ControlledSchedule::rejoin);
    }

    @Test
    @DisplayName("and the first call of a thread a worker started")
    void closedUnderAnArrival() throws InterruptedException {
        ControlledSchedule schedule = open(1);
        closeWhileACallIsOnItsWay(schedule, null, ControlledSchedule::point);
    }

    /**
     * Closes the round while a second thread waits for the schedule's own lock with its call. The first worker holds
     * that lock during a step, in which the schedule asks a lock of the test whether it is still held.
     *
     * @param enter how the second thread comes into the round, or {@code null} for one the first worker starts
     */
    private static void closeWhileACallIsOnItsWay(ControlledSchedule schedule, Runnable enter, Runnable call)
            throws InterruptedException {
        CountDownLatch in = new CountDownLatch(1);
        CountDownLatch go = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        boolean[] calling = {false};
        Thread second = new Thread(() -> {
            try {
                if (enter != null) {
                    enter.run();
                }
                in.countDown();
                await(go);
                synchronized (calling) {
                    calling[0] = true;
                }
                call.run();
            } catch (Throwable e) { // NOPMD - reported by the test
                failure.set(e);
            }
        }, "on-its-way");
        boolean[] closing = {false};
        ReentrantLock asked = new ReentrantLock() {
            private static final long serialVersionUID = 1L;

            @Override
            public boolean isHeldByCurrentThread() {
                if (closing[0]) {
                    closing[0] = false;
                    go.countDown();
                    awaitParked(second, calling);
                    schedule.close();
                }
                return super.isHeldByCurrentThread();
            }
        };
        Thread first = new Thread(() -> {
            schedule.enter(0);
            asked.lock();
            ControlledSchedule.acquired(asked);
            if (enter == null) {
                ControlledSchedule.starting(second);
                second.start();
            }
            while (in.getCount() > 0) {
                ControlledSchedule.point();   // gives the second thread its turn
            }
            closing[0] = true;
            ControlledSchedule.point();
            schedule.leave();
        }, "closes-the-round");
        first.start();
        if (enter != null) {
            second.start();
        }
        first.join();
        second.join();
        assertNull(failure.get());
        assertFalse(closing[0], "the round was closed during the step");
    }

    @Test
    @DisplayName("a worker that enters again after leaving gets a turn")
    void enteringAgain() {
        ControlledSchedule schedule = open(1);
        schedule.enter(0);
        schedule.leave();

        schedule.enter(0);
        ControlledSchedule.point();

        assertEquals(1, schedule.summary().steps());
    }

    @Test
    @DisplayName("leaving a round one is not in changes neither")
    void leavingAnotherRound() {
        ControlledSchedule mine = open(1);
        ControlledSchedule other = open(1);
        other.leave();
        mine.enter(0);

        other.leave();
        ControlledSchedule.point();

        assertEquals(1, mine.summary().steps(), "still in its own round");
        assertEquals(0, other.summary().steps());
    }

    @Test
    @DisplayName("work started for a run counts as outside it only when none of its own workers started it")
    void workStartedByAWorker() {
        Object run = new Object();
        ControlledSchedule mine = ControlledSchedule.open(1, 7L, 3, run);
        opened.add(mine);
        Object otherRun = new Object();
        ControlledSchedule other = ControlledSchedule.open(1, 7L, 3, otherRun);
        opened.add(other);
        assertNull(ControlledSchedule.runOfTheCallingWorker());
        mine.enter(0);
        assertSame(run, ControlledSchedule.runOfTheCallingWorker());

        ControlledSchedule.workStarting(run);
        ControlledSchedule.workStarting(otherRun);

        assertEquals(0, mine.summary().outside());
        assertEquals(1, other.summary().outside());
    }

    @Test
    @DisplayName("waiting for a task or a thread the round does not know is one step")
    void waitingForAStranger() {
        ControlledSchedule other = open(1);
        other.enter(0);
        Object otherTask = ControlledSchedule.submitting();
        assertNotNull(otherTask);
        other.leave();
        ControlledSchedule schedule = open(1);
        schedule.enter(0);

        ControlledSchedule.awaitingTask(otherTask);
        ControlledSchedule.joining(new Thread(() -> { }));

        assertEquals(2, schedule.summary().steps());
        assertEquals(0, schedule.summary().escapes());
        ControlledSchedule.taskAbandoned(otherTask);
        ControlledSchedule.taskAbandoned(otherTask);
        assertEquals(0, other.summary().escapes(), "a task given up twice is given up once");
    }

    @Test
    @DisplayName("the lock of a condition is found among the locks the worker still holds")
    void lockOfACondition() {
        ControlledSchedule schedule = open(1);
        ReentrantLock gone = new ReentrantLock();
        ReentrantLock other = new ReentrantLock();
        ReentrantLock its = new ReentrantLock();
        Condition condition = its.newCondition();
        Object monitor = new Object();
        schedule.enter(0);
        synchronized (monitor) {
            other.lock();
            its.lock();
            try {
                for (Object held : List.of(monitor, gone, other, its)) {
                    ControlledSchedule.acquired(held);
                }
                assertSame(its, ControlledSchedule.lockOf(condition));
                assertNull(ControlledSchedule.lockOf(gone.newCondition()), "not held any more");
            } finally {
                its.unlock();
                other.unlock();
            }
        }
    }

    @Test
    @DisplayName("holds that ended unseen are dropped together at the next step")
    void holdsThatEndedUnseen() {
        ControlledSchedule schedule = open(1);
        Object first = new Object();
        Object second = new Object();
        schedule.enter(0);
        ControlledSchedule.acquired(first);
        ControlledSchedule.acquired(second);

        ControlledSchedule.point();

        assertEquals(0, ControlledSchedule.releasingForWait(first));
        assertEquals(0, ControlledSchedule.releasingForWait(second));
    }

    @Test
    @DisplayName("a worker gives back only what it holds itself")
    void anotherWorkersHold() throws InterruptedException {
        ControlledSchedule schedule = open(2);
        Object monitor = new Object();
        int[] given = {-1, -1};
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch tried = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            schedule.enter(0);
            assertTrue(ControlledSchedule.stepOutside());
            synchronized (monitor) {
                ControlledSchedule.acquired(monitor);
                ControlledSchedule.acquired(monitor);
                held.countDown();
                await(tried);
                given[0] = ControlledSchedule.releasingForWait(monitor);
            }
            ControlledSchedule.rejoin();
            schedule.leave();
        }, "holder");
        Thread other = new Thread(() -> {
            schedule.enter(1);
            assertTrue(ControlledSchedule.stepOutside());
            await(held);
            ControlledSchedule.released(monitor);
            given[1] = ControlledSchedule.releasingForWait(monitor);
            tried.countDown();
            ControlledSchedule.rejoin();
            schedule.leave();
        }, "other");
        holder.start();
        other.start();
        holder.join();
        other.join();

        assertEquals(0, given[1], "the other worker holds nothing");
        assertEquals(2, given[0], "and took none of the holder's two entries");
    }

    @Test
    @DisplayName("a thread that ended while every worker was outside is done, not an escape")
    void aChildThatEndedUnseen() throws InterruptedException {
        ControlledSchedule schedule = open(2);
        CountDownLatch bothOut = new CountDownLatch(2);
        CountDownLatch childEnded = new CountDownLatch(1);
        Thread child = new Thread(() -> { }, "takes-no-step");
        Thread back = new Thread(() -> {
            schedule.enter(0);
            ControlledSchedule.starting(child);
            assertTrue(ControlledSchedule.stepOutside());
            bothOut.countDown();
            await(bothOut);
            child.start();
            join(child);
            childEnded.countDown();
            ControlledSchedule.rejoin();
            ControlledSchedule.joining(child);
            schedule.leave();
        }, "back-first");
        Thread late = new Thread(() -> {
            schedule.enter(1);
            assertTrue(ControlledSchedule.stepOutside());
            bothOut.countDown();
            await(childEnded);
            awaitWaiting(back);
            sleep(50);                  // the waiting worker looks every millisecond
            ControlledSchedule.rejoin();
            schedule.leave();
        }, "back-late");
        back.start();
        late.start();
        back.join();
        late.join();

        assertEquals(0, schedule.summary().escapes());
    }

    @Test
    @DisplayName("a blocked entry is the same entry only from the same frames")
    void sameEntry() {
        StackTraceElement hook = new StackTraceElement(ControlledSchedule.class.getName(), "acquired", null, 1);
        StackTraceElement at = new StackTraceElement("app.Bean", "enter", "Bean.java", 10);
        StackTraceElement laterInIt = new StackTraceElement("app.Bean", "enter", "Bean.java", 11);
        StackTraceElement caller = new StackTraceElement("app.Main", "run", "Main.java", 20);
        StackTraceElement elsewhereInCaller = new StackTraceElement("app.Main", "run", "Main.java", 21);
        StackTraceElement otherMethod = new StackTraceElement("app.Bean", "leave", "Bean.java", 10);
        StackTraceElement otherClass = new StackTraceElement("app.Other", "enter", "Bean.java", 10);
        StackTraceElement[] blocked = {at, caller};

        assertTrue(ControlledSchedule.sameEntry(blocked, new StackTraceElement[] {hook, at, caller}));
        assertTrue(ControlledSchedule.sameEntry(blocked, new StackTraceElement[] {hook, laterInIt, caller}),
                "the call after the entry is on a line of its own");
        assertFalse(ControlledSchedule.sameEntry(null, blocked));
        assertFalse(ControlledSchedule.sameEntry(blocked, new StackTraceElement[] {hook}));
        assertFalse(ControlledSchedule.sameEntry(new StackTraceElement[0], new StackTraceElement[] {hook}));
        assertFalse(ControlledSchedule.sameEntry(blocked, new StackTraceElement[] {hook, at}));
        assertFalse(ControlledSchedule.sameEntry(blocked, new StackTraceElement[] {hook, otherMethod, caller}));
        assertFalse(ControlledSchedule.sameEntry(blocked, new StackTraceElement[] {hook, otherClass, caller}));
        assertFalse(ControlledSchedule.sameEntry(blocked, new StackTraceElement[] {hook, at, elsewhereInCaller}));
    }

    @Test
    @DisplayName("a summary made without the newer counts reads them as zero")
    void olderSummaries() {
        assertEquals(new ControlledSchedule.Summary(7L, 3L, 2, 1, 4, 0), new ControlledSchedule.Summary(7L, 3L, 2, 1, 4));
        assertEquals(new ControlledSchedule.Summary(7L, 3L, 2, 1, 0, 0), new ControlledSchedule.Summary(7L, 3L, 2, 1));
        assertEquals(0, new ControlledSchedule.Summary(7L, 3L, 2, 1, 4, 5).atMonitors());
        assertNull(new ControlledSchedule.Summary(7L, 3L, 2, 1, 4, 5).stranger());
    }

    private static void everyCallGoesStraightThrough() {
        Object lock = new Object();
        ControlledSchedule.point();
        assertFalse(ControlledSchedule.stepOutside());
        ControlledSchedule.rejoin();
        ControlledSchedule.starting(new Thread(() -> { }));
        assertNull(ControlledSchedule.submitting());
        ControlledSchedule.awaitingTask(null);
        ControlledSchedule.joining(new Thread(() -> { }));
        ControlledSchedule.acquiring(lock);
        ControlledSchedule.acquired(lock);
        ControlledSchedule.released(lock);
        ControlledSchedule.acquireAbandoned(lock);
        assertEquals(0, ControlledSchedule.releasingForWait(lock));
        assertNull(ControlledSchedule.lockOf(new ReentrantLock().newCondition()));
        ControlledSchedule.reacquiredAfterWait(lock, 1);
        ControlledSchedule.reacquiredAfterWait(lock, 0);
    }

    /** Waits until the thread is parked in its call, which for a call into the schedule is on the schedule's lock. */
    private static void awaitParked(Thread thread, boolean[] calling) {
        while (thread.isAlive()) {
            synchronized (calling) {
                if (calling[0] && thread.getState() == Thread.State.WAITING) {
                    return;
                }
            }
            Thread.onSpinWait();
        }
    }

    private static void awaitWaiting(Thread thread) {
        while (thread.isAlive() && thread.getState() != Thread.State.TIMED_WAITING) {
            Thread.onSpinWait();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS), "waited 30 s in vain");
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private static void join(Thread thread) {
        try {
            thread.join();
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }
}
