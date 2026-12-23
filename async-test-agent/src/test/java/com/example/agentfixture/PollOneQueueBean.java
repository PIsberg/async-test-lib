package com.example.agentfixture;

import java.util.Queue;
import java.util.concurrent.BlockingQueue;

/**
 * Takes one job after checking for one, through {@code poll} (#1278). The unchecked forms use what
 * {@code poll} returned as if the check still held: two callers that both see the queue non-empty
 * both poll, and the second gets a job its check never saw, or {@code null} on the last one. The
 * checked forms test the result, which is the safe take. The blocking forms reach the same calls
 * through a {@code BlockingQueue}-typed reference, which a different weaver table substitutes.
 */
public class PollOneQueueBean {

    private final Queue<Object> queue;
    private final BlockingQueue<Object> blocking;

    /**
     * @param queue the queue to take from, which also names it in a report
     * @param jobs  how many jobs to put in it first
     */
    public PollOneQueueBean(BlockingQueue<Object> queue, int jobs) {
        this.queue = queue;
        this.blocking = queue;
        for (int i = 0; i < jobs; i++) {
            queue.add("job-" + i);
        }
    }

    /**
     * @param queue a queue that is not a {@code BlockingQueue}
     * @param jobs  how many jobs to put in it first
     */
    public PollOneQueueBean(Queue<Object> queue, int jobs) {
        this.queue = queue;
        this.blocking = null;
        for (int i = 0; i < jobs; i++) {
            queue.add("job-" + i);
        }
    }

    public int pollOneUnchecked(Runnable afterCheck) {
        boolean any = !queue.isEmpty();
        afterCheck.run();
        return any ? queue.poll().hashCode() : 0;
    }

    public int pollOneChecked(Runnable afterCheck) {
        boolean any = !queue.isEmpty();
        afterCheck.run();
        if (any) {
            Object job = queue.poll();
            return job == null ? 0 : job.hashCode();
        }
        return 0;
    }

    /** A job with nothing to close; each is its own instance, as each take must be. */
    private static final class ClosableJob implements AutoCloseable {
        @Override
        public void close() {
            // nothing held
        }
    }

    /**
     * {@return a bean whose jobs are unstarted threads, for {@link #pollOneUncheckedAndInterrupt}}
     *
     * @param queue the queue to take from, which also names it in a report
     * @param jobs  how many threads to put in it first
     */
    public static PollOneQueueBean ofThreads(BlockingQueue<Object> queue, int jobs) {
        PollOneQueueBean bean = new PollOneQueueBean(queue, 0);
        for (int i = 0; i < jobs; i++) {
            queue.add(new Thread(() -> { }, "job-" + i));
        }
        return bean;
    }

    /**
     * The unchecked take that interrupts what it took. The interrupt weaver inserts a hook before
     * the call with a copy of the polled thread (#2098), which must not read as a test of it.
     *
     * @param afterCheck run between the check and the take
     */
    public void pollOneUncheckedAndInterrupt(Runnable afterCheck) {
        boolean any = !blocking.isEmpty();
        afterCheck.run();
        if (any) {
            ((Thread) blocking.poll()).interrupt();
        }
    }

    /**
     * {@return a bean whose jobs can be closed, for {@link #pollOneUncheckedAndClose}}
     *
     * @param queue the queue to take from, which also names it in a report
     * @param jobs  how many jobs to put in it first
     */
    public static PollOneQueueBean ofCloseables(BlockingQueue<Object> queue, int jobs) {
        PollOneQueueBean bean = new PollOneQueueBean(queue, 0);
        for (int i = 0; i < jobs; i++) {
            queue.add(new ClosableJob());
        }
        return bean;
    }

    /**
     * The unchecked take that closes what it took. The close is woven too (#1986), and a hook
     * handed the polled job must not read as a test of it.
     *
     * @param afterCheck run between the check and the poll
     * @throws Exception what the job's close throws
     */
    public void pollOneUncheckedAndClose(Runnable afterCheck) throws Exception {
        boolean any = !blocking.isEmpty();
        afterCheck.run();
        if (any) {
            ((AutoCloseable) blocking.poll()).close();
        }
    }

    /**
     * The unchecked take inside a {@code catch (InterruptedException e)}, in a method javac gives a
     * {@code max_stack} of 2 (#1964 review). The handler weaver inserts two values at the catch's
     * start; an analysis that read the method with the original {@code max_stack} failed on it and
     * called every poll in it checked.
     *
     * @param afterCheck run between the check and the take
     */
    public void pollOneUncheckedInACatch(Runnable afterCheck) {
        try {
            boolean any = !blocking.isEmpty();
            afterCheck.run();
            if (any) {
                blocking.poll().hashCode();
                Thread.sleep(0);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public int pollOneBlockingUnchecked(Runnable afterCheck) {
        boolean any = !blocking.isEmpty();
        afterCheck.run();
        return any ? blocking.poll().hashCode() : 0;
    }

    public int pollOneBlockingChecked(Runnable afterCheck) {
        boolean any = !blocking.isEmpty();
        afterCheck.run();
        if (any) {
            Object job = blocking.poll();
            return job == null ? 0 : job.hashCode();
        }
        return 0;
    }
}
