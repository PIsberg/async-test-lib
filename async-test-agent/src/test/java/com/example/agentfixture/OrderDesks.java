package com.example.agentfixture;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Order desks that complete a future with their lock held, and desks that release it first (#2327). It
 * records nothing: the woven completions, locks and waits are the only feed.
 */
public final class OrderDesks {

    private static final Object DESK = new Object();
    private static final ReentrantLock COUNTER = new ReentrantLock();
    private static int confirmed;

    private OrderDesks() {
    }

    /** The bug: the audit takes its lock inside the desk's. */
    public static void confirmedInsideTheBlock(OrderAudit audit) {
        CompletableFuture<String> order = audit.follow(new CompletableFuture<>());
        synchronized (DESK) {
            confirmed++;
            order.complete("confirmed");
        }
    }

    /** The bug with a lock object and a failure: the mail waits inside the critical section. */
    public static void failedUnderTheLock(OrderAudit audit) {
        CompletableFuture<String> order = new CompletableFuture<>();
        audit.mailWhenFailed(order);
        COUNTER.lock();
        try {
            confirmed++;
            order.completeExceptionally(new IllegalStateException("sold out"));
        } finally {
            COUNTER.unlock();
        }
    }

    /** A smaller one: somebody else's function runs, and only stores a value. */
    public static synchronized void confirmedInASynchronizedMethod(OrderAudit audit) {
        CompletableFuture<String> order = new CompletableFuture<>();
        audit.remember(order);
        order.complete("confirmed");
    }

    /** Correct: the lock guards the count, and the future is completed after it. */
    public static void confirmedAfterTheBlock(OrderAudit audit) {
        CompletableFuture<String> order = audit.follow(new CompletableFuture<>());
        synchronized (DESK) {
            confirmed++;
        }
        order.complete("confirmed");
    }

    /** Correct: the audit runs on a thread of its own. */
    public static void auditedOnAnotherThread(OrderAudit audit) {
        CompletableFuture<String> order = new CompletableFuture<>();
        CompletableFuture<Void> audited = audit.followOnAnotherThread(order);
        synchronized (DESK) {
            confirmed++;
            order.complete("confirmed");
        }
        audited.join();
    }

    /** Correct: the only function that follows is the desk's own, and it neither locks nor waits. */
    public static void countedByTheDeskItself() {
        CompletableFuture<String> order = new CompletableFuture<>();
        order.thenAccept(state -> confirmed++);
        synchronized (DESK) {
            order.complete("confirmed");
        }
    }
}
