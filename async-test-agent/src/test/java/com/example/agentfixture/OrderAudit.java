package com.example.agentfixture;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.ReentrantLock;

/** What follows the orders of {@link OrderDesks}, with a lock of its own (#2327). */
public final class OrderAudit {

    private final ReentrantLock lock = new ReentrantLock();
    private int noted;
    private volatile String last;

    CompletableFuture<String> follow(CompletableFuture<String> order) {
        order.thenAccept(state -> note());
        return order;
    }

    CompletableFuture<Void> followOnAnotherThread(CompletableFuture<String> order) {
        return order.thenAcceptAsync(state -> note(), Thread::startVirtualThread);
    }

    void mailWhenFailed(CompletableFuture<String> order) {
        order.exceptionally(failure -> mail());
    }

    void remember(CompletableFuture<String> order) {
        order.thenAccept(state -> last = state);
    }

    private void note() {
        lock.lock();
        try {
            noted++;
        } finally {
            lock.unlock();
        }
    }

    private static String mail() {
        try {
            Thread.sleep(1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return "sold out";
    }
}
