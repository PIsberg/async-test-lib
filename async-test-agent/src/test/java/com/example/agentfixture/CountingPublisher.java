package com.example.agentfixture;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@link WindowedPublisher} with the work-in-progress counter as the class itself (#2105), the way
 * RxJava's {@code QueueDrainObserver} and Reactor's drain operators extend {@code AtomicInteger}:
 * every add is {@code this.getAndIncrement()} or {@code this.addAndGet(n)}, a call javac names by
 * this class, not by {@code AtomicInteger}. The drain logic, the window and the fix are
 * {@link WindowedPublisher}'s.
 */
public final class CountingPublisher extends AtomicInteger implements Runnable {

    private static final long serialVersionUID = 1L;

    private final transient Queue<CompletableFuture<Void>> queue = new ConcurrentLinkedQueue<>();
    private final transient Executor loop;
    private final transient Executor acks;
    private final int window;
    private final boolean reopenOnAck;
    /** Touched only on the loop's single thread. */
    private int inFlight;

    public CountingPublisher(Executor loop, Executor acks, int window, boolean reopenOnAck) {
        this.loop = loop;
        this.acks = acks;
        this.window = window;
        this.reopenOnAck = reopenOnAck;
    }

    /** {@return a future the acknowledgement of this message completes} */
    public CompletableFuture<Void> publish() {
        CompletableFuture<Void> acked = new CompletableFuture<>();
        queue.offer(acked);
        if (getAndIncrement() == 0) {
            loop.execute(this);
        }
        return acked;
    }

    @Override
    public void run() {
        List<CompletableFuture<Void>> sent = new ArrayList<>();
        while (inFlight < window) {
            CompletableFuture<Void> next = queue.poll();
            if (next == null) {
                break;
            }
            inFlight++;
            sent.add(next);
        }
        if (!sent.isEmpty() && addAndGet(-sent.size()) > 0) {
            loop.execute(this);
        }
        for (CompletableFuture<Void> message : sent) {
            acks.execute(() -> loop.execute(() -> acknowledged(message)));
        }
    }

    private void acknowledged(CompletableFuture<Void> acked) {
        inFlight--;
        acked.complete(null);
        if (reopenOnAck && get() > 0) {
            loop.execute(this);
        }
    }
}
