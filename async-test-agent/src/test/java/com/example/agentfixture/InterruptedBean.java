package com.example.agentfixture;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;

/** Work that another thread interrupts, and that then reads what that one wrote (JLS 17.4.4). */
public class InterruptedBean {

    /** What everybody updates. */
    private static final class Box {
        private int value;
    }

    /** How the work finds that it was interrupted. */
    public enum Finds {
        A_CATCH, A_FINALLY, THE_CLEARED_FLAG, THE_FLAG, THE_FLAG_OF_THE_THREAD
    }

    /** What interrupts it. */
    public enum By {
        INTERRUPT, A_METHOD_REFERENCE, CANCEL, CANCEL_OF_AN_OWN_TASK, CANCEL_OF_AN_EXECUTED_TASK, SHUTDOWN_NOW
    }

    private final Box box = new Box();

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

    /** Hands the work over, updates, and interrupts it; {@code late} is another update after that, and a race. */
    public int updateAndInterrupt(ExecutorService pool, Finds finds, By by, Runnable begun, Runnable waitUntilBegun,
                                  Runnable ended, Runnable waitUntilEnded, boolean late) {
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
            case SHUTDOWN_NOW -> {
                pool.execute(work);
                waitUntilBegun.run();
                box.value++;
                pool.shutdownNow();
            }
        }
        if (late) {
            box.value++;
        }
        waitUntilEnded.run();
        return 1;
    }
}
