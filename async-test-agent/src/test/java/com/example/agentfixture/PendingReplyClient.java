package com.example.agentfixture;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A client that keeps each request's reply future in a map until the reply comes (#1803).
 *
 * <p>{@link #sendLost()} is the defect: its reply never comes, so its future stays in the map,
 * pending, and anyone who later asks for it waits forever. The other two are correct and must stay
 * silent: the reply comes and completes the future, or the request is cancelled and its future taken
 * back out of the map.
 */
public final class PendingReplyClient {

    private static final int SLOTS = 64;

    private final Map<Long, CompletableFuture<String>> pending = new ConcurrentHashMap<>();
    private final Queue<CompletableFuture<String>> waiters = new ConcurrentLinkedQueue<>();
    private final List<CompletableFuture<String>> slots =
            Collections.synchronizedList(new ArrayList<>(Collections.nCopies(SLOTS, null)));
    private final AtomicLong ids = new AtomicLong();

    /** Sends a request whose reply is lost: nothing ever completes its future. */
    public void sendLost() {
        pending.put(ids.incrementAndGet(), new CompletableFuture<>());
    }

    /** Sends a request built by {@code computeIfAbsent} whose reply is lost, too. */
    public void sendLostThroughCompute() {
        pending.computeIfAbsent(ids.incrementAndGet(), id -> new CompletableFuture<>());
    }

    /** Queues for a turn that never comes: the future stays in the queue, pending (#1854). */
    public void queueForever() {
        waiters.add(new CompletableFuture<>());
    }

    /** Queues two at once for turns that never come (#1854). */
    public void queueTwoForever() {
        waiters.addAll(List.of(new CompletableFuture<String>(), new CompletableFuture<String>()));
    }

    /** Takes a slot of its own whose reply never comes (#1854). */
    public void holdASlotForever() {
        slots.set((int) (ids.incrementAndGet() % SLOTS), new CompletableFuture<>());
    }

    /** Takes a slot and gives it back. */
    public void holdASlotAndFreeIt() {
        int slot = (int) (ids.incrementAndGet() % SLOTS);
        slots.set(slot, new CompletableFuture<>());
        slots.set(slot, null);
    }

    /** Queues for a turn and gets it. */
    public void queueAndGetATurn() {
        CompletableFuture<String> turn = new CompletableFuture<>();
        waiters.add(turn);
        if (waiters.remove(turn)) {
            turn.complete("yours");
        }
    }

    /** Sends a request and receives its reply. */
    public void sendAndReceive() {
        long id = ids.incrementAndGet();
        pending.put(id, new CompletableFuture<>());
        CompletableFuture<String> reply = pending.remove(id);
        if (reply != null) {
            reply.complete("pong");
        }
    }

    /** Sends a request and then cancels it, so its future leaves the map. */
    public void sendThenCancel() {
        long id = ids.incrementAndGet();
        pending.put(id, new CompletableFuture<>());
        pending.remove(id);
    }
}
