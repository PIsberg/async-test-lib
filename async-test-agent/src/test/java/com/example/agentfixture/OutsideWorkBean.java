package com.example.agentfixture;

import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RecursiveAction;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * A worker that races work it hands to something a controlled round does not control (#2297). Each
 * body looks at the field once the work has written it, waiting without blocking, so no worker ever
 * leaves the schedule. Unmodified code.
 */
public final class OutsideWorkBean {

    private volatile int written;

    /** Fails once the task of a scheduler has written: whether it had is the machine's doing. */
    public void readsWhatAScheduledTaskWrote(ScheduledExecutorService scheduler) {
        scheduler.schedule(this::write, 0, TimeUnit.NANOSECONDS);
        awaitWrite();
        throw new AssertionError("the read came after the write");
    }

    /** As {@link #readsWhatAScheduledTaskWrote}, for a completion service. */
    public void racesACompletionService(ExecutorService pool) {
        new ExecutorCompletionService<Object>(pool).submit(this::write, null);
        awaitWrite();
    }

    /** As {@link #readsWhatAScheduledTaskWrote}, for a fork/join task. */
    public void racesAForkJoinTask(ForkJoinPool pool) {
        pool.execute(new RecursiveAction() {
            @Override
            protected void compute() {
                write();
            }
        });
        awaitWrite();
    }

    /** As {@link #readsWhatAScheduledTaskWrote}, for a timer. */
    public void racesATimerTask(Timer timer) {
        timer.schedule(new TimerTask() {
            @Override
            public void run() {
                write();
            }
        }, 0);
        awaitWrite();
    }

    /** Arms a timeout and cancels it in time, as correct code does. */
    public void cancelsATimeout(ScheduledExecutorService scheduler) {
        Future<?> timeout = scheduler.schedule(this::write, 1, TimeUnit.HOURS);
        written = 2;
        timeout.cancel(false);
    }

    /** Hands over a task that writes once {@code held} returns, and does not wait for it. */
    public void leavesATaskBehind(ExecutorService pool, Runnable held) {
        pool.submit(() -> {
            held.run();
            write();
        });
    }

    /** As {@link #readsWhatAScheduledTaskWrote}, for an executor of a library, such as an event loop. */
    public void racesAnEventLoop(Executor loop) {
        loop.execute(this::write);
        awaitWrite();
    }

    /** As {@link #racesAnEventLoop}, for a task whose future is wanted. */
    public void racesASubmittedTask(ExecutorService loop) {
        loop.submit(this::write);
        awaitWrite();
    }

    /** As {@link #readsWhatAScheduledTaskWrote}, for a task of a class of the JDK's own, which says nothing about whose it is. */
    public void readsWhatAFutureTaskWrote(Executor loop) {
        loop.execute(new FutureTask<>(this::write, null));
        readsTheWrite();
    }

    /** As {@link #readsWhatAScheduledTaskWrote}, for whatever wrote through {@link #writes}. */
    public void readsTheWrite() {
        awaitWrite();
        throw new AssertionError("the read came after the write");
    }

    /** A write for code that is not woven to hand over. */
    public void writes() {
        write();
    }

    /** Hands over a task and does not look whether it ran. */
    public void handsOver(Executor executor) {
        executor.execute(this::write);
    }

    /** One look at the field, by whoever asks. */
    public int looks() {
        return written;
    }

    /** Waits for what {@link #leavesATaskBehind} left. */
    public void meetsWhatWasLeftBehind() {
        awaitWrite();
    }

    private void write() {
        written = 1;
    }

    private void awaitWrite() {
        while (written != 1) {
            Thread.onSpinWait();
        }
    }
}
