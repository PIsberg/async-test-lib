package com.example.agentfixture;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@link WindowedPublisher} whose drain is scheduled with {@code submit} or a zero-delay
 * {@code schedule} rather than {@code execute} (#2105): the drain logic, the window and the fix are
 * the same, only the call that schedules the drain differs.
 */
public final class SubmittingPublisher implements Runnable {

    /** The call that schedules the drain. */
    public enum Via { SUBMIT, SCHEDULE }


    private final Queue<CompletableFuture<Void>> queue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger queued = new AtomicInteger();
    private final ScheduledExecutorService loop;
    private final Via via;
    private final Executor acks;
    private final int window;
    private final boolean reopenOnAck;
    /** Touched only on the loop's single thread. */
    private int inFlight;

    public SubmittingPublisher(ScheduledExecutorService loop, Via via, Executor acks, int window,
                               boolean reopenOnAck) {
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
            drain();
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
        if (!sent.isEmpty() && queued.addAndGet(-sent.size()) > 0) {
            drain();
        }
        // The acknowledgements go out only now, so on the single loop thread the run scheduled just
        // above always comes before them and finds the window full, as a broker's reply over the
        // network would; sent earlier, an ack could reach the loop first and reopen the window.
        for (CompletableFuture<Void> message : sent) {
            acks.execute(() -> loop.execute(() -> acknowledged(message)));
        }
    }

    private void acknowledged(CompletableFuture<Void> acked) {
        inFlight--;
        acked.complete(null);
        if (reopenOnAck && queued.get() > 0) {
            drain();
        }
    }

    private void drain() {
        if (via == Via.SUBMIT) {
            loop.submit(this);
        } else {
            loop.schedule(this, 0, TimeUnit.MILLISECONDS);
        }
    }
}
