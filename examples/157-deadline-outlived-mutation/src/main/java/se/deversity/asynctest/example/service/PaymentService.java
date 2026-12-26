package se.deversity.asynctest.example.service;

import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Charges an order through a slow gateway, retrying once when the first attempt times out.
 *
 * <p>The timeout is {@code orTimeout}: it bounds the caller's wait, not the attempt. The
 * {@link #zombieAttempts} service lets a timed-out attempt finish and write the ledger beside the
 * retry, so the order is charged twice. The {@link #cooperativeAttempts} service has the attempt
 * check its bounded future before writing, and a timed-out attempt applies nothing.
 */
public final class PaymentService {

    /** Told about each attempt and each ledger write. */
    public interface Probe {
        /** A probe that watches nothing. */
        Probe NONE = new Probe() { };

        /**
         * An attempt was started and bounded.
         *
         * @param bounded the future the caller waits on
         * @param attempt the attempt
         */
        default void bounded(CompletableFuture<?> bounded, Object attempt) { }

        /**
         * An attempt is about to write the ledger.
         *
         * @param attempt the attempt
         */
        default void writing(Object attempt) { }
    }

    private final boolean cooperative;
    private final Probe probe;
    private final Queue<String> ledger = new ConcurrentLinkedQueue<>();

    private PaymentService(boolean cooperative, Probe probe) {
        this.cooperative = cooperative;
        this.probe = probe;
    }

    /**
     * @param probe where a test watches
     * @return a service whose timed-out attempts still write
     */
    public static PaymentService zombieAttempts(Probe probe) {
        return new PaymentService(false, probe);
    }

    /**
     * @param probe where a test watches
     * @return a service whose attempts stop at their deadline
     */
    public static PaymentService cooperativeAttempts(Probe probe) {
        return new PaymentService(true, probe);
    }

    /** @return every ledger entry written */
    public Queue<String> ledger() {
        return ledger;
    }

    /**
     * Charges {@code order}. The gateway answers the first attempt only after {@code gateway} is
     * released, which the caller does once it has given up and retried.
     *
     * @param order     the order id
     * @param timeoutMs how long the caller waits for the first attempt
     */
    public void charge(String order, long timeoutMs) {
        CountDownLatch gateway = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch firstDone = new CountDownLatch(1);
        Object first = new Object();
        AtomicReference<CompletableFuture<String>> boundedRef = new AtomicReference<>();
        CompletableFuture<String> attempt = CompletableFuture.supplyAsync(() -> {
            started.countDown();
            try {
                gateway.await();                              // the slow gateway call
                CompletableFuture<String> bounded = boundedRef.get();
                if (!cooperative || bounded == null || !bounded.isDone()) {
                    probe.writing(first);
                    ledger.add(order + ":charged");
                }
                return order + ":receipt";
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } finally {
                firstDone.countDown();
            }
        }, task -> new Thread(task, "payment-attempt").start());
        // The deadline has to pass while the attempt runs. A future that times out before its task
        // starts never runs the task, so there would be no attempt to outlive anything.
        try {
            started.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        CompletableFuture<String> bounded = attempt.orTimeout(timeoutMs, TimeUnit.MILLISECONDS);
        boundedRef.set(bounded);
        probe.bounded(bounded, first);
        try {
            bounded.join();
        } catch (CompletionException timedOut) {
            ledger.add(order + ":charged");                   // the retry, which answers at once
        }
        gateway.countDown();
        try {
            firstDone.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
