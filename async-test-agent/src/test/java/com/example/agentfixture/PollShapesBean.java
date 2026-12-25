package com.example.agentfixture;

import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionService;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.Delayed;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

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

    /** The poll of something else than a queue. */
    public static Object uncheckedCompletion(CompletionService<Object> service) throws Exception {
        return service.poll().get();
    }

    public static Object uncheckedCompletionThroughALocal(CompletionService<Object> service) throws Exception {
        Future<Object> done = service.poll();
        return done.get();
    }

    public static void uncheckedDelay(DelayQueue<Delayed> queue) {
        queue.poll().getDelay(TimeUnit.SECONDS);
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

    /**
     * A pool that reads its own queue, so the agent puts a call before every cast in the method that
     * reads it (#2229): an unchecked poll there is still unchecked (#2242 review).
     */
    public static final class DrainingPool extends ThreadPoolExecutor {

        public DrainingPool() {
            super(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        }

        public void runNext() {
            getQueue().poll().run();
        }

        public void runNextIfAny() {
            Runnable next = getQueue().poll();
            if (next != null) {
                next.run();
            }
        }
    }
}
