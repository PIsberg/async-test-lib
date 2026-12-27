package com.example.agentfixture;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Work that another thread interrupts, and that then reads what that one wrote (JLS 17.4.4). */
public class InterruptedBean {

    /** What everybody updates. */
    private static final class Box {
        private int value;
    }

    /** How the work finds that it was interrupted. */
    public enum Finds {
        A_CATCH, A_FINALLY, THE_CLEARED_FLAG, A_REFERENCE_TO_THE_CLEARED_FLAG, THE_FLAG, THE_FLAG_OF_THE_THREAD
    }

    /** What interrupts it. */
    public enum By {
        INTERRUPT, A_METHOD_REFERENCE, AN_INTERRUPT_OF_ITS_OWN, INTERRUPT_OF_ITS_GROUP, CANCEL, CANCEL_OF_AN_OWN_TASK,
        CANCEL_OF_AN_EXECUTED_TASK, A_CANCEL_OF_ITS_OWN, SHUTDOWN_NOW, SHUTDOWN_NOW_AROUND_ANOTHER_POOL, SHUTDOWN_NOW_IN_A_STAGE,
        INVOKE_ANY, INVOKE_ALL_OUT_OF_TIME, CLOSE_THAT_IS_INTERRUPTED
    }

    private final Box box = new Box();

    /** A thread that says in its {@code interrupt()} what it is interrupted for, as one that closes its socket there does. */
    private static final class ClosingThread extends Thread {
        private final Box closed;

        ClosingThread(Runnable work, Box closed) {
            super(work);
            this.closed = closed;
        }

        @Override
        public void interrupt() {
            closed.value++;
            super.interrupt();
        }
    }

    /** A task that says in its {@code cancel} what it is cancelled for. */
    private static final class ClosingTask extends FutureTask<Integer> {
        private final Box closed;

        ClosingTask(Runnable work, Box closed) {
            super(work, 1);
            this.closed = closed;
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            closed.value++;
            return super.cancel(mayInterruptIfRunning);
        }
    }

    /** Makes no update until it finds itself interrupted. */
    private void work(Finds finds, Runnable begun, Runnable ended) {
        begun.run();
        try {
            switch (finds) {
                case A_CATCH -> {
                    try {
                        Thread.sleep(60_000);
                    } catch (InterruptedException e) {
                        box.value++;
                    }
                }
                case A_FINALLY -> inAFinally();
                case THE_CLEARED_FLAG -> {
                    while (!Thread.interrupted()) {
                        Thread.onSpinWait();
                    }
                    box.value++;
                }
                case A_REFERENCE_TO_THE_CLEARED_FLAG -> {
                    BooleanSupplier interrupted = Thread::interrupted;
                    while (!interrupted.getAsBoolean()) {
                        Thread.onSpinWait();
                    }
                    box.value++;
                }
                case THE_FLAG -> {
                    while (!Thread.currentThread().isInterrupted()) {
                        Thread.onSpinWait();
                    }
                    box.value++;
                }
                case THE_FLAG_OF_THE_THREAD -> {
                    Thread self = Thread.currentThread();
                    while (!self.isInterrupted()) {
                        Thread.onSpinWait();
                    }
                    box.value++;
                }
            }
        } finally {
            ended.run();
        }
    }

    private void inAFinally() {
        try {
            try {
                Thread.sleep(60_000);
            } finally {
                box.value++;
            }
        } catch (InterruptedException e) {
            box.value++;
        }
    }

    /**
     * Hands the work over, updates, and interrupts it; {@code late} is another update after that, and a race.
     *
     * @param pool one of two threads
     * @param full one that has its caller run what it is given
     */
    public int updateAndInterrupt(ExecutorService pool, ExecutorService full, Finds finds, By by, Runnable begun, Runnable waitUntilBegun,
                                  Runnable ended, Runnable waitUntilEnded, boolean late) throws Exception {
        Runnable work = () -> work(finds, begun, ended);
        switch (by) {
            case INTERRUPT, A_METHOD_REFERENCE -> {
                Thread thread = new Thread(work);
                thread.start();
                waitUntilBegun.run();
                box.value++;
                if (by == By.INTERRUPT) {
                    thread.interrupt();
                } else {
                    Runnable interrupts = thread::interrupt;
                    interrupts.run();
                }
            }
            case AN_INTERRUPT_OF_ITS_OWN -> {
                Thread thread = new ClosingThread(work, box);
                thread.start();
                waitUntilBegun.run();
                thread.interrupt();
            }
            case INTERRUPT_OF_ITS_GROUP -> {
                ThreadGroup group = new ThreadGroup("interrupted");
                new Thread(new ThreadGroup(group, "inner"), work).start();
                waitUntilBegun.run();
                box.value++;
                group.interrupt();
            }
            case CANCEL -> {
                Future<?> future = pool.submit(work);
                waitUntilBegun.run();
                box.value++;
                future.cancel(true);
            }
            case CANCEL_OF_AN_OWN_TASK -> {
                FutureTask<Integer> task = new FutureTask<>(work, 1);
                new Thread(task).start();
                waitUntilBegun.run();
                box.value++;
                task.cancel(true);
            }
            case CANCEL_OF_AN_EXECUTED_TASK -> {
                FutureTask<Integer> task = new FutureTask<>(work, 1);
                pool.execute(task);
                waitUntilBegun.run();
                box.value++;
                task.cancel(true);
            }
            case A_CANCEL_OF_ITS_OWN -> {
                FutureTask<Integer> task = new ClosingTask(work, box);
                pool.execute(task);
                waitUntilBegun.run();
                task.cancel(true);
            }
            case SHUTDOWN_NOW -> {
                pool.execute(work);
                waitUntilBegun.run();
                box.value++;
                pool.shutdownNow();
            }
            case SHUTDOWN_NOW_AROUND_ANOTHER_POOL -> {
                pool.execute(() -> full.submit(work));
                waitUntilBegun.run();
                box.value++;
                pool.shutdownNow();
            }
            case SHUTDOWN_NOW_IN_A_STAGE -> {
                CompletableFuture.completedFuture(1).thenAcceptAsync(one -> work.run(), pool);
                waitUntilBegun.run();
                box.value++;
                pool.shutdownNow();
            }
            case INVOKE_ANY -> pool.invokeAny(List.of(Executors.callable(work, 2), () -> { // it is not said whose 1 it was
                waitUntilBegun.run();
                box.value++;
                return 1;
            }));
            case INVOKE_ALL_OUT_OF_TIME -> pool.invokeAll(List.of(() -> {
                waitUntilBegun.run();
                box.value++;
                return 1;
            }, Executors.callable(work, 1)), 1, TimeUnit.SECONDS);
            case CLOSE_THAT_IS_INTERRUPTED -> {
                pool.execute(work);
                waitUntilBegun.run();
                Thread closing = new Thread(() -> pool.close());
                closing.start();
                while (closing.getState() != Thread.State.TIMED_WAITING && closing.getState() != Thread.State.WAITING) {
                    Thread.onSpinWait();
                }
                box.value++;
                closing.interrupt();
            }
        }
        if (late) {
            box.value++;
        }
        waitUntilEnded.run();
        return 1;
    }
}
