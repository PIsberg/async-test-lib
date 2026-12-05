package com.example.agentfixture;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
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

    private final Map<Long, CompletableFuture<String>> pending = new ConcurrentHashMap<>();
    private final AtomicLong ids = new AtomicLong();

    /** Sends a request whose reply is lost: nothing ever completes its future. */
    public void sendLost() {
        pending.put(ids.incrementAndGet(), new CompletableFuture<>());
    }

    /** Sends a request built by {@code computeIfAbsent} whose reply is lost, too. */
    public void sendLostThroughCompute() {
        pending.computeIfAbsent(ids.incrementAndGet(), id -> new CompletableFuture<>());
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
