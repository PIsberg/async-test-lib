package com.example.agentfixture;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;

/**
 * {@link WindowedPublisher} whose drain takes its work off through a swap (#2105): a
 * {@code compareAndSet} loop, or {@code updateAndGet}. Producers add with {@code getAndIncrement},
 * which opens the gate; a swap counts only on a counter an add already gates. Or its counter is a
 * {@code volatile int} field moved by an {@code AtomicIntegerFieldUpdater}, as Reactor's operators
 * keep {@code WIP} (#2105), or a {@code long} counter: an {@code AtomicLong} taken by {@code addAndGet}
 * ({@code LONG}), or a {@code volatile long} field an {@code AtomicLongFieldUpdater} moves, taken by
 * {@code updateAndGet} ({@code LONG_FIELD}), each also taken by a {@code weakCompareAndSet} loop
 * ({@code LONG_WEAK}, {@code LONG_FIELD_WEAK}), or an {@code AtomicInteger} the drain takes with
 * {@code set} ({@code STORE}), its adds and the take under one lock, since a store would otherwise
 * lose an add made between its read and its write; or a field counter the drain takes with a direct
 * write ({@code wip = left}, {@code FIELD_WRITE}, {@code LONG_FIELD_WRITE}), under the same lock. The
 * drain logic, the window and the fix are the same.
 */
public final class SwappingPublisher implements Runnable {

    /**
     * The form the drain takes through, or a field counter taken by {@code addAndGet}
     * ({@code FIELD}) or {@code updateAndGet} ({@code FIELD_UPDATE}).
     */
    public enum Via { CAS, UPDATE, FIELD, FIELD_UPDATE, LONG, LONG_FIELD, LONG_WEAK, LONG_FIELD_WEAK, STORE, FIELD_WRITE, LONG_FIELD_WRITE }

    private static final long HELD_ACK_MILLIS = 300;

    private static final AtomicIntegerFieldUpdater<SwappingPublisher> WIP =
            AtomicIntegerFieldUpdater.newUpdater(SwappingPublisher.class, "wip");

    private final Queue<CompletableFuture<Void>> queue = new ConcurrentLinkedQueue<>();
    private static final AtomicLongFieldUpdater<SwappingPublisher> LONG_WIP =
            AtomicLongFieldUpdater.newUpdater(SwappingPublisher.class, "longWip");

    private final AtomicInteger queued = new AtomicInteger();
    /** Serializes the adds and the store that takes when {@link Via#STORE}. */
    private final Object storeLock = new Object();
    private final AtomicLong queuedLong = new AtomicLong();
    /** The counter when {@link Via#FIELD} or {@link Via#FIELD_UPDATE}. */
    private volatile int wip;
    /** The counter when {@link Via#LONG_FIELD}. */
    private volatile long longWip;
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
        long before = switch (via) {
            case FIELD, FIELD_UPDATE -> WIP.getAndIncrement(this);
            case LONG, LONG_WEAK -> queuedLong.getAndIncrement();
            case LONG_FIELD, LONG_FIELD_WEAK -> LONG_WIP.getAndIncrement(this);
            case CAS, UPDATE -> queued.getAndIncrement();
            case STORE -> storeAdd();
            case FIELD_WRITE -> fieldWriteAdd();
            case LONG_FIELD_WRITE -> longFieldWriteAdd();
        };
        if (before == 0) {
            loop.execute(this);
        }
        return acked;
    }

    /** {@return the work still counted} */
    private long counted() {
        return switch (via) {
            case FIELD, FIELD_UPDATE, FIELD_WRITE -> wip;
            case LONG, LONG_WEAK -> queuedLong.get();
            case LONG_FIELD, LONG_FIELD_WEAK, LONG_FIELD_WRITE -> longWip;
            case CAS, UPDATE, STORE -> queued.get();
        };
    }

    /** {@return the count before this add, made under the lock the store that takes holds} */
    private int storeAdd() {
        synchronized (storeLock) {
            return queued.getAndIncrement();
        }
    }

    /** {@return the count before this add through the updater, under the lock the direct write holds} */
    private int fieldWriteAdd() {
        synchronized (storeLock) {
            return WIP.getAndIncrement(this);
        }
    }

    /** {@link #fieldWriteAdd} for the long field. */
    private long longFieldWriteAdd() {
        synchronized (storeLock) {
            return LONG_WIP.getAndIncrement(this);
        }
    }

    /** {@return the value left after taking {@code taken} with a direct write to the field} */
    private int takeByFieldWrite(int taken) {
        synchronized (storeLock) {
            int left = wip - taken;
            wip = left;
            return left;
        }
    }

    /** {@link #takeByFieldWrite} for the long field. */
    private long takeByLongFieldWrite(int taken) {
        synchronized (storeLock) {
            long left = longWip - taken;
            longWip = left;
            return left;
        }
    }

    /** {@return the value left after taking {@code taken} with a plain set} */
    private int takeByStore(int taken) {
        synchronized (storeLock) {
            int left = queued.get() - taken;
            queued.set(left);
            return left;
        }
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

    /** {@return the value left after taking {@code taken} through the deprecated, plain weakCompareAndSet} */
    @SuppressWarnings("deprecation") // the form under test
    private long takeByWeakSwap(int taken) {
        for (;;) {
            long seen = queuedLong.get();
            if (queuedLong.weakCompareAndSet(seen, seen - taken)) {
                return seen - taken;
            }
        }
    }

    /** {@return the value left after taking {@code taken} from the long field through weakCompareAndSet} */
    private long takeFieldByWeakSwap(int taken) {
        for (;;) {
            long seen = LONG_WIP.get(this);
            if (LONG_WIP.weakCompareAndSet(this, seen, seen - taken)) {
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
        long left = switch (via) {
            case UPDATE -> queued.updateAndGet(v -> v - taken);
            case FIELD -> WIP.addAndGet(this, -taken);
            case FIELD_UPDATE -> WIP.updateAndGet(this, v -> v - taken);
            case LONG -> queuedLong.addAndGet(-taken);
            case LONG_FIELD -> LONG_WIP.updateAndGet(this, v -> v - taken);
            case LONG_WEAK -> takeByWeakSwap(taken);
            case LONG_FIELD_WEAK -> takeFieldByWeakSwap(taken);
            case CAS -> takeBySwap(taken);
            case STORE -> takeByStore(taken);
            case FIELD_WRITE -> takeByFieldWrite(taken);
            case LONG_FIELD_WRITE -> takeByLongFieldWrite(taken);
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
        if (reopenOnAck && counted() > 0) {
            loop.execute(this);
        }
    }
}
