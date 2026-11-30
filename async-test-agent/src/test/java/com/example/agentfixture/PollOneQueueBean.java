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
