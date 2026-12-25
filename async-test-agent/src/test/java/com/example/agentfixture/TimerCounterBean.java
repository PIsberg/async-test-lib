package com.example.agentfixture;

import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.CountDownLatch;

/**
 * A counter a {@code java.util.Timer} task bumps while the thread that scheduled it bumps it too
 * (#1351). The schedule orders the scheduler's earlier writes before the task, and the latch orders
 * the task before the scheduler's later reads, but the two increments in between race. The guarded
 * twin takes one lock around both.
 */
public class TimerCounterBean {

    private final Timer timer = new Timer("timer-counter", true);
    private final Object lock = new Object();
    private int count;
    private int guardedCount;
    private int countInTheThirdRun;
    private int guardedInTheThirdRun;

    public void bumpBesideATimerTask() throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        timer.schedule(new TimerTask() {
            @Override
            public void run() {
                count++;
                done.countDown();
            }
        }, 0L);
        count++;
        done.await();
    }

    public void bumpBesideATimerTaskUnderALock() throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        timer.schedule(new TimerTask() {
            @Override
            public void run() {
                synchronized (lock) {
                    guardedCount++;
                }
                done.countDown();
            }
        }, 0L);
        synchronized (lock) {
            guardedCount++;
        }
        done.await();
    }

    /** As {@link #bumpBesideATimerTask}, in the third run of a periodic task. */
    public void bumpBesideTheThirdRun() throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        TimerTask periodic = new TimerTask() {
            private int run;

            @Override
            public void run() {
                if (++run == 3) {
                    countInTheThirdRun++;
                    done.countDown();
                }
            }
        };
        timer.schedule(periodic, 0L, 1L);
        countInTheThirdRun++;
        done.await();
        periodic.cancel();
    }

    public void bumpBesideTheThirdRunUnderALock() throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        TimerTask periodic = new TimerTask() {
            private int run;

            @Override
            public void run() {
                if (++run == 3) {
                    synchronized (lock) {
                        guardedInTheThirdRun++;
                    }
                    done.countDown();
                }
            }
        };
        timer.schedule(periodic, 0L, 1L);
        synchronized (lock) {
            guardedInTheThirdRun++;
        }
        done.await();
        periodic.cancel();
    }

    public int total() {
        synchronized (lock) {
            return count + guardedCount + countInTheThirdRun + guardedInTheThirdRun;
        }
    }
}
