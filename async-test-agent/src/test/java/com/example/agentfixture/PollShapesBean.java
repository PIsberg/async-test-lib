package com.example.agentfixture;

import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.BlockingQueue;

/**
 * Every way a call site can use what {@code poll()} returned (#1278). The unchecked ones
 * dereference it as if a check made before still held; the checked ones are the safe take the
 * check-then-act rule must leave silent.
 */
public final class PollShapesBean {

    private PollShapesBean() {
    }

    /** A holder whose field an unchecked poll reads. */
    public static final class Job {
        public int id;
    }

    public static void uncheckedCall(Queue<Runnable> queue) {
        queue.poll().run();
    }

    public static void uncheckedThroughALocal(Queue<Runnable> queue) {
        Runnable job = queue.poll();
        job.run();
    }

    public static int uncheckedField(Queue<Job> queue) {
        return queue.poll().id;
    }

    public static void uncheckedClosed(Queue<AutoCloseable> queue) throws Exception {
        queue.poll().close();
    }

    public static void uncheckedBlocking(BlockingQueue<Runnable> queue) {
        queue.poll().run();
    }

    public static void checkedIfNull(Queue<Runnable> queue) {
        Runnable job = queue.poll();
        if (job != null) {
            job.run();
        }
    }

    public static void checkedLoop(Queue<Runnable> queue) {
        Runnable job;
        while ((job = queue.poll()) != null) {
            job.run();
        }
    }

    public static void checkedBlocking(BlockingQueue<Runnable> queue) {
        Runnable job = queue.poll();
        if (job != null) {
            job.run();
        }
    }

    public static void discarded(Queue<Runnable> queue) {
        queue.poll();
    }

    public static void passedOn(Queue<Runnable> queue, List<Runnable> out) {
        out.add(queue.poll());
    }

    public static Runnable returned(Queue<Runnable> queue) {
        return queue.poll();
    }

    public static void requiredNonNull(Queue<Runnable> queue) {
        Objects.requireNonNull(queue.poll()).run();
    }
}
