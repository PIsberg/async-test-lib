package com.example.agentfixture;

import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A publisher with a send window, drained the work-in-progress way (#1950): the HiveMQ MQTT client
 * 1.4.2 outgoing handler's shape, in plain code the agent weaves.
 *
 * <p>{@link #publish()} queues a message and schedules the drain only when its add found the
 * counter at 0. The drain sends while the window has room, takes what it sent off the counter and
 * schedules itself again while messages remain. With the window full that next run sends nothing
 * and returns, the counter still above 0, so no later publish schedules it either. An
 * acknowledgement frees a slot; with {@code reopenOnAck} it schedules the drain while the counter
 * is above 0, which is the fix, and without it the messages past the first window wait forever.
 */
public final class WindowedPublisher implements Runnable {

    private final Queue<CompletableFuture<Void>> queue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger queued = new AtomicInteger();
    private final Executor loop;
    private final Executor acks;
    private final int window;
    private final boolean reopenOnAck;
    /** Touched only on the loop's single thread. */
    private int inFlight;

    public WindowedPublisher(Executor loop, Executor acks, int window, boolean reopenOnAck) {
        this.loop = loop;
        this.acks = acks;
        this.window = window;
        this.reopenOnAck = reopenOnAck;
    }

    /** {@return a future the acknowledgement of this message completes} */
    public CompletableFuture<Void> publish() {
        CompletableFuture<Void> acked = new CompletableFuture<>();
        queue.offer(acked);
        if (queued.getAndIncrement() == 0) {
            loop.execute(this);
        }
        return acked;
    }

    @Override
    public void run() {
        int sent = 0;
        while (inFlight < window) {
            CompletableFuture<Void> next = queue.poll();
            if (next == null) {
                break;
            }
            inFlight++;
            sent++;
            acks.execute(() -> loop.execute(() -> acknowledged(next)));
        }
        if (sent > 0 && queued.addAndGet(-sent) > 0) {
            loop.execute(this);
        }
    }

    private void acknowledged(CompletableFuture<Void> acked) {
        inFlight--;
        acked.complete(null);
        if (reopenOnAck && queued.get() > 0) {
            loop.execute(this);
        }
    }
}
