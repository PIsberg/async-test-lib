package com.example.agentfixture;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@link CountingPublisher} whose class extends {@code AtomicLong} instead (#2105): every add is
 * {@code this.getAndIncrement()} or {@code this.addAndGet(n)}, a call javac names by this class, not by
 * {@code AtomicLong}. The drain logic, the window and the fix are the same.
 */
public final class LongCountingPublisher extends AtomicLong implements Runnable {

    private static final long serialVersionUID = 1L;

    private final transient Queue<CompletableFuture<Void>> queue = new ConcurrentLinkedQueue<>();
    private final transient Executor loop;
    private final transient Executor acks;
    private final int window;
    private final boolean reopenOnAck;
    /** Touched only on the loop's single thread. */
    private int inFlight;

    public LongCountingPublisher(Executor loop, Executor acks, int window, boolean reopenOnAck) {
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
