package com.example.agentfixture;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;

/**
 * {@link WindowedPublisher} whose drain takes its work off through a swap (#2105): a
 * {@code compareAndSet} loop, or {@code updateAndGet}. Producers add with {@code getAndIncrement},
 * which opens the gate; a swap counts only on a counter an add already gates. Or its counter is a
 * {@code volatile int} field moved by an {@code AtomicIntegerFieldUpdater}, as Reactor's operators
 * keep {@code WIP} (#2105). The drain logic, the window and the fix are the same.
 */
public final class SwappingPublisher implements Runnable {

    /**
     * The form the drain takes through, or a field counter taken by {@code addAndGet}
     * ({@code FIELD}) or {@code updateAndGet} ({@code FIELD_UPDATE}).
     */
    public enum Via { CAS, UPDATE, FIELD, FIELD_UPDATE }

    private static final long HELD_ACK_MILLIS = 300;

    private static final AtomicIntegerFieldUpdater<SwappingPublisher> WIP =
            AtomicIntegerFieldUpdater.newUpdater(SwappingPublisher.class, "wip");

    private final Queue<CompletableFuture<Void>> queue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger queued = new AtomicInteger();
    /** The counter when {@link Via#FIELD} or {@link Via#FIELD_UPDATE}. */
    private volatile int wip;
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
        if ((onField() ? WIP.getAndIncrement(this) : queued.getAndIncrement()) == 0) {
            loop.execute(this);
        }
        return acked;
    }

    private boolean onField() {
        return via == Via.FIELD || via == Via.FIELD_UPDATE;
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
        int left = switch (via) {
            case UPDATE -> queued.updateAndGet(v -> v - taken);
            case FIELD -> WIP.addAndGet(this, -taken);
            case FIELD_UPDATE -> WIP.updateAndGet(this, v -> v - taken);
            case CAS -> takeBySwap(taken);
        };
        if (taken > 0 && left > 0) {
            loop.execute(this);
        }
        for (CompletableFuture<Void> message : sent) {
            acks.execute(() -> {
                holdBack();
                loop.execute(() -> acknowledged(message));
            });
        }
    }

    /**
     * A publisher that never reopens holds each acknowledgement back {@value #HELD_ACK_MILLIS} ms, so
     * its window is still full when the rest of a round publishes, however the threads are spread
     * out. Without it, a 2-core runner let threads publish one at a time, each acknowledged before
     * the next, so a publisher drained everything and never stalled (20 of 24 timeouts in CI).
     */
    private void holdBack() {
        if (reopenOnAck) {
            return;
        }
        try {
            Thread.sleep(HELD_ACK_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void acknowledged(CompletableFuture<Void> acked) {
        inFlight--;
        acked.complete(null);
        if (reopenOnAck && (onField() ? wip : queued.get()) > 0) {
            loop.execute(this);
        }
    }
}
