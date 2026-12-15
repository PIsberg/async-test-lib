package com.example.agentfixture;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Charges a payment through an attempt bounded by {@code orTimeout}, recording nothing (#2186). The
 * attempt takes longer than its deadline, so the caller has given up by the time it writes the
 * ledger it was handed: {@link #chargeIgnoringTheDeadline} writes anyway, the defect, and
 * {@link #chargeCheckingTheDeadline} asks its bounded future first, the fix.
 */
public class PaymentAttempts {

    private final Map<String, Integer> ledger = new ConcurrentHashMap<>();

    /** The attempt writes the ledger whether or not its caller still waits. */
    public void chargeIgnoringTheDeadline() {
        charge(false);
    }

    /** The attempt writes the ledger only while its bounded future is not done. */
    public void chargeCheckingTheDeadline() {
        charge(true);
    }

    private void charge(boolean checks) {
        AtomicReference<CompletableFuture<String>> self = new AtomicReference<>();
        CountDownLatch finished = new CountDownLatch(1);
        CompletableFuture<String> bounded = CompletableFuture.supplyAsync(() -> {
            try {
                Thread.sleep(40);
                boolean late = self.get() != null && self.get().isDone();
                if (!checks || !late) {
                    ledger.merge(Thread.currentThread().getName(), 1, Integer::sum);
                }
                return "charged";
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "interrupted";
            } finally {
                finished.countDown();
            }
        }).orTimeout(2, TimeUnit.MILLISECONDS);
        self.set(bounded);
        try {
            bounded.join();
        } catch (CompletionException timedOut) {
            // The caller gives up here; the attempt runs on.
        }
        try {
            finished.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
