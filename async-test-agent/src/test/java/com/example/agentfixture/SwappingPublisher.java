package com.example.agentfixture;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@link WindowedPublisher} whose drain takes its work off through a swap (#2105): a
 * {@code compareAndSet} loop, or {@code updateAndGet}. Producers add with {@code getAndIncrement},
 * which opens the gate; a swap counts only on a counter an add already gates. The drain logic, the
 * window and the fix are the same.
 */
public final class SwappingPublisher implements Runnable {

    /** The form the drain takes through. */
    public enum Via { CAS, UPDATE }

    private final Queue<CompletableFuture<Void>> queue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger queued = new AtomicInteger();
    private final Executor loop;
    private final Via via;
    private final Executor acks;
    private final int window;
    private final boolean reopenOnAck;
    /** Touched only on the loop's single thread. */
    private int inFlight;

    public SwappingPublisher(Executor loop, Via via, Executor acks, int window, boolean reopenOnAck) {
        this.loop = loop;
        this.via = via;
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

    /** {@return the value left after taking {@code taken} through a compareAndSet loop} */
    private int takeBySwap(int taken) {
        for (;;) {
            int seen = queued.get();
            if (queued.compareAndSet(seen, seen - taken)) {
                return seen - taken;
            }
        }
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
        int taken = sent.size();
        int left = via == Via.UPDATE ? queued.updateAndGet(v -> v - taken) : takeBySwap(taken);
        if (taken > 0 && left > 0) {
            loop.execute(this);
        }
        for (CompletableFuture<Void> message : sent) {
            acks.execute(() -> loop.execute(() -> acknowledged(message)));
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
