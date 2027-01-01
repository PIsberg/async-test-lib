package se.deversity.asynctest.telemetry;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.RecordsStandIn;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code watch()} runs in a waiting worker that holds the schedule's own lock, and must not count
 * the running worker as escaped when all it waits for is that lock (#1065).
 *
 * <p>The running worker sets its {@code inside} flag before it takes the lock, and {@code watch()}
 * reads the flag before the thread state, so a worker that entered the schedule's code between the
 * two reads was seen {@code WAITING} with the flag still false and counted as an escape. The window
 * is nanoseconds wide, so a stress test would almost never hit it; this test builds the state the
 * window leaves behind instead: the running worker queued on the schedule's lock with the flag
 * false, while the test holds the lock and calls {@code watch()} as a waiting worker would. That
 * needs the private lock and method, read by reflection.
 */
class ControlledScheduleWatchTest {

    @Test
    void aWorkerQueuedOnTheSchedulesOwnLockHasNotEscaped() throws Exception {
        ControlledSchedule schedule = ControlledSchedule.open(1, 7L);
        Field lockField = ControlledSchedule.class.getDeclaredField("lock");
        lockField.setAccessible(true);
        ReentrantLock lock = (ReentrantLock) lockField.get(schedule);
        Method watch = ControlledSchedule.class.getDeclaredMethod("watch");
        watch.setAccessible(true);

        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch queue = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            schedule.enter(0);
            running.countDown();
            try {
                queue.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            // What a point does just after watch() read inside: take the schedule's lock. The
            // flag is still false here, which is the state the race leaves.
            lock.lock();
            lock.unlock();
            schedule.leave();
        }, "running-worker");
        worker.start();
        try {
            assertTrue(running.await(10, TimeUnit.SECONDS), "the only worker gets the first turn");
            lock.lock();
            try {
                queue.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                // Queued, not merely still waiting on the latch, which is WAITING too.
                while (!(lock.hasQueuedThread(worker) && worker.getState() == Thread.State.WAITING)
                        && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
                assertTrue(lock.hasQueuedThread(worker), "the worker queues on the schedule's lock");

                watch.invoke(schedule);

                assertEquals(0, schedule.summary().escapes(),
                        "the running worker waits for nothing but the schedule's own lock, which"
                                + " the watching worker holds; that is not an escape");
            } finally {
                lock.unlock();
            }
            worker.join(TimeUnit.SECONDS.toMillis(10));
        } finally {
            schedule.close();
        }
    }

    @Test
    void aWorkerWaitingInTheLibrarysOwnRecordsHasNotEscaped() throws Exception {
        // After a collection the reference handler holds the lock of the queue HappensBefore polls
        // at a hook, and the body has nothing to do with that wait (#2370).
        Object lockOfTheRecords = new Object();
        assertEquals(0, escapesOfAWorkerThat(() -> RecordsStandIn.waitFor(lockOfTheRecords), lockOfTheRecords),
                "the library's own records wait for a lock of theirs, and the body did not stop");
    }

    @Test
    void aWorkerWaitingInTheBodyHasEscaped() throws Exception {
        Object lockOfTheBody = new Object();
        assertEquals(1, escapesOfAWorkerThat(() -> enter(lockOfTheBody), lockOfTheBody),
                "the body waits for a lock the schedule knows nothing of");
    }

    @Test
    void aWorkerWaitingInTheUsersCodeCalledFromTheRecordsHasEscaped() throws Exception {
        Object lockOfTheBody = new Object();
        assertEquals(1, escapesOfAWorkerThat(() -> RecordsStandIn.call(() -> enter(lockOfTheBody)), lockOfTheBody),
                "a key's own equals waits, not the records that called it");
    }

    @Test
    void aWorkerThatWentOnToTheSchedulesOwnLockHasNotEscaped() throws Exception {
        // Seen blocked in the records, it reaches its next point before its stack is read.
        ControlledSchedule schedule = ControlledSchedule.open(1, 7L);
        Field lockField = ControlledSchedule.class.getDeclaredField("lock");
        lockField.setAccessible(true);
        ReentrantLock lock = (ReentrantLock) lockField.get(schedule);
        Thread worker = new Thread(() -> schedule.enter(0), "queued-worker");
        lock.lock();
        try {
            worker.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!(lock.hasQueuedThread(worker) && worker.getState() == Thread.State.WAITING)
                    && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertTrue(lock.hasQueuedThread(worker), "the worker queues on the schedule's lock");
            assertTrue(schedule.goesOnByItself(worker), "it waits for the lock the watching worker holds");
        } finally {
            lock.unlock();
            worker.join(TimeUnit.SECONDS.toMillis(10));
            schedule.close();
        }
    }

    private static void enter(Object monitor) {
        synchronized (monitor) {
            monitor.notifyAll();
        }
    }

    /** {@return the escapes counted by one look at the only worker, while {@code waits} waits for {@code monitor}} */
    private static int escapesOfAWorkerThat(Runnable waits, Object monitor) throws Exception {
        ControlledSchedule schedule = ControlledSchedule.open(1, 7L);
        Method watch = ControlledSchedule.class.getDeclaredMethod("watch");
        watch.setAccessible(true);
        Field lockField = ControlledSchedule.class.getDeclaredField("lock");
        lockField.setAccessible(true);
        ReentrantLock lock = (ReentrantLock) lockField.get(schedule);
        CountDownLatch running = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            schedule.enter(0);
            running.countDown();
            waits.run();
            schedule.leave();
        }, "running-worker");
        try {
            synchronized (monitor) {
                worker.start();
                assertTrue(running.await(10, TimeUnit.SECONDS), "the only worker gets the first turn");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (worker.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
                assertEquals(Thread.State.BLOCKED, worker.getState(), "the worker waits for the monitor");
                lock.lock();
                try {
                    watch.invoke(schedule);
                } finally {
                    lock.unlock();
                }
                return schedule.summary().escapes();
            }
        } finally {
            worker.join(TimeUnit.SECONDS.toMillis(10));
            schedule.close();
        }
    }

    @Test
    void anArrivingChildQueuedOnTheSchedulesOwnLockHasNotEscaped() throws Exception {
        // The same race on the child path (#1072): a child granted the turn arrives through join(),
        // which takes the schedule's lock before it fills its slot, so watch() takes the
        // watchArriving branch and must not read that wait as an escape.
        ControlledSchedule schedule = ControlledSchedule.open(1, 7L);
        Field lockField = ControlledSchedule.class.getDeclaredField("lock");
        lockField.setAccessible(true);
        ReentrantLock lock = (ReentrantLock) lockField.get(schedule);
        Method watch = ControlledSchedule.class.getDeclaredMethod("watch");
        watch.setAccessible(true);

        Thread child = new Thread(() -> {
            // What join() does first: take the schedule's lock, before the child has a slot.
            lock.lock();
            lock.unlock();
        }, "arriving-child");
        Thread worker = new Thread(() -> {
            schedule.enter(0);
            ControlledSchedule.starting(child);
            schedule.leave(); // the round goes to the only ready slot: the child
        }, "adopting-worker");
        try {
            worker.start();
            worker.join(TimeUnit.SECONDS.toMillis(10));
            lock.lock();
            try {
                child.start();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!(lock.hasQueuedThread(child) && child.getState() == Thread.State.WAITING)
                        && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
                assertTrue(lock.hasQueuedThread(child), "the child queues on the schedule's lock");

                watch.invoke(schedule);

                assertEquals(0, schedule.summary().escapes(),
                        "the arriving child waits for nothing but the schedule's own lock, which the"
                                + " watching worker holds; that is not an escape");
            } finally {
                lock.unlock();
            }
            child.join(TimeUnit.SECONDS.toMillis(10));
        } finally {
            schedule.close();
        }
    }

    @Test
    void aWorkerThatNeverJoinsIsCountedAsAnEscape() throws Exception {
        // watch()'s !started branch (#1117): a round of two whose second worker never calls
        // enter(), as when it fails between the start barrier and the body. The first must not
        // wait out the round, and starting without the second is a decision no seed replays.
        ControlledSchedule schedule = ControlledSchedule.open(2, 7L);
        CountDownLatch ran = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            schedule.enter(0);
            ran.countDown();
            schedule.leave();
        }, "the-worker-that-joined");
        try {
            worker.start();
            assertTrue(ran.await(10, TimeUnit.SECONDS),
                    "the worker that joined waited for one that never will");
            worker.join(TimeUnit.SECONDS.toMillis(10));
            assertEquals(1, schedule.summary().escapes(),
                    "starting the round without a worker is one escape");
        } finally {
            schedule.close();
        }
    }

    @Test
    void aChildThatEndsWhileNobodyRunsIsDone_andTheJoinerGetsTheRound() throws Exception {
        // watch()'s started && childEnded() branch (#1117). The only worker adopts a child that
        // blocks before its first point and then waits to join it: the child, granted the round,
        // escapes (1), and with the worker joining a child that is not done nobody can run, so the
        // round is held by no one. The child then ends. Only childEnded() notices that; without it
        // the joiner waits until the round is closed.
        ControlledSchedule schedule = ControlledSchedule.open(1, 7L);
        CountDownLatch release = new CountDownLatch(1);
        Thread child = new Thread(() -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "blocked-child");
        CountDownLatch joined = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            schedule.enter(0);
            ControlledSchedule.starting(child);
            child.start();
            ControlledSchedule.joining(child);
            joined.countDown();
            schedule.leave();
        }, "joining-worker");
        try {
            worker.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (schedule.summary().escapes() < 1 && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertEquals(1, schedule.summary().escapes(), "the blocked child escapes once");
            release.countDown();
            child.join(TimeUnit.SECONDS.toMillis(10));

            assertTrue(joined.await(10, TimeUnit.SECONDS),
                    "the child ended while nobody held the round, and the joiner never got it back");
            worker.join(TimeUnit.SECONDS.toMillis(10));
            assertEquals(1, schedule.summary().escapes(),
                    "a child that ended is done, not a second escape");
        } finally {
            release.countDown();
            schedule.close();
        }
    }
}
