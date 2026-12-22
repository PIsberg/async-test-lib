package se.deversity.asynctest;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.jspecify.annotations.Nullable;
import se.deversity.vibetags.annotations.AIContract;
import se.deversity.vibetags.annotations.AIPublicAPI;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Utility class providing asynchronous assertions and polling mechanisms.
 *
 * <p>These methods allow test code to wait for asynchronous conditions to be met
 * without hardcoding thread sleep times, which makes tests less flaky and faster.
 *
 * <p>These wait for the code under test. To assert on what the detectors reported about it, see
 * {@link AsyncFindings}.
 *
 * @see AsyncFindings
 * @since 1.0.0
 */
@AIContract(reason = "Public assertion utility API for AsyncTest consumers. awaitUntil() and capture() are used directly in user test code — method signatures and semantics must not change without a major version bump.")
@AIPublicAPI
@API(status = Status.STABLE)
public class AsyncAssert {

    /** The longest bound {@link #assertDeliveryRecovers} takes; ten times it still fits a long of nanoseconds. */
    private static final Duration MAX_DELIVERY_BOUND = Duration.ofDays(1);

    /** Poll interval used by the {@code awaitUntil} overloads that do not take one. */
    private static final Duration DEFAULT_POLL_INTERVAL = Duration.ofMillis(10);

    /**
     * Polls the condition until it returns true. Throws AssertionError if the timeout is reached.
     *
     * @param condition the predicate to poll; exceptions thrown during polling are treated as
     *                   "not yet true" and ignored
     * @param timeout   maximum time to wait before failing
     * @throws AssertionError if {@code timeout} elapses before {@code condition} returns {@code true}
     */
    public static void awaitUntil(Callable<Boolean> condition, Duration timeout) {
        awaitUntil(condition, timeout, DEFAULT_POLL_INTERVAL, null);
    }

    /**
     * Polls the condition until it returns true, labelling the failure with {@code description}.
     *
     * <p>The description is what turns "Condition not met within 5000 ms" into a message that
     * names the thing being waited for, which is the difference between a diagnosable CI failure
     * and a rerun.
     *
     * @param condition   the predicate to poll; exceptions thrown during polling are treated as
     *                    "not yet true" and ignored
     * @param timeout     maximum time to wait before failing
     * @param description what the caller is waiting for, e.g. {@code "queue drained"}
     * @throws AssertionError if {@code timeout} elapses before {@code condition} returns {@code true}
     * @since 1.9.0
     */
    public static void awaitUntil(Callable<Boolean> condition, Duration timeout, String description) {
        awaitUntil(condition, timeout, DEFAULT_POLL_INTERVAL, description);
    }

    /**
     * Polls the condition until it returns true, sleeping {@code pollInterval} between attempts.
     * Throws AssertionError if the timeout is reached.
     *
     * @param condition    the predicate to poll; exceptions thrown during polling are treated as
     *                     "not yet true" and ignored
     * @param timeout      maximum time to wait before failing
     * @param pollInterval time to sleep between poll attempts
     * @throws AssertionError if {@code timeout} elapses before {@code condition} returns {@code true},
     *                        or if the polling thread is interrupted
     */
    public static void awaitUntil(Callable<Boolean> condition, Duration timeout, Duration pollInterval) {
        awaitUntil(condition, timeout, pollInterval, null);
    }

    /**
     * Polls the condition until it returns true, sleeping {@code pollInterval} between attempts
     * and labelling the failure with {@code description}.
     *
     * <p>The condition is evaluated before the first sleep and again after the last one, so a
     * condition that turns true inside the timeout window is never reported as a timeout, and a
     * poll interval longer than the remaining budget is clamped rather than slept through. The
     * timeout therefore bounds the sleeping, not the number of evaluations: the condition is
     * always evaluated at least once, including at {@link Duration#ZERO}.
     *
     * <p>Only {@link Exception} is treated as "not yet true". An {@link Error} thrown by the
     * condition — including the {@link AssertionError} of a nested assertion — propagates
     * immediately rather than being retried until the deadline. An {@link InterruptedException}
     * thrown by the condition ends polling at once, as an interrupt of the poll's own sleep does:
     * the interrupt status is restored and an {@link AssertionError} thrown (#1502).
     *
     * @param condition    the predicate to poll; exceptions thrown during polling are treated as
     *                     "not yet true" and reported on failure
     * @param timeout      maximum time to wait before failing
     * @param pollInterval time to sleep between poll attempts
     * @param description  what the caller is waiting for, or {@code null} for no label
     * @throws IllegalArgumentException if {@code condition}, {@code timeout} or {@code pollInterval} is null
     * @throws AssertionError if {@code timeout} elapses before {@code condition} returns {@code true},
     *                        or if the polling thread is interrupted
     * @since 1.9.0
     */
    public static void awaitUntil(Callable<Boolean> condition, Duration timeout,
                                  Duration pollInterval, @Nullable String description) {
        if (condition == null) throw new IllegalArgumentException("condition must not be null");
        if (timeout == null) throw new IllegalArgumentException("timeout must not be null");
        if (pollInterval == null) throw new IllegalArgumentException("pollInterval must not be null");

        long deadline = System.nanoTime() + timeout.toNanos();
        Exception lastError = null;
        int attempts = 0;

        while (true) {
            attempts++;
            try {
                if (Boolean.TRUE.equals(condition.call())) {
                    return;
                }
                lastError = null;
            } catch (InterruptedException e) {
                // The condition was interrupted, as a latch or queue wait is when the round is
                // cancelled: the JDK cleared the status before throwing, so it is restored and
                // polling stops, or the cancelled worker would poll on to the timeout (#1502).
                Thread.currentThread().interrupt();
                throw new AssertionError("Polling interrupted", e);
            } catch (Exception e) { // NOPMD AvoidCatchingGenericException — polling deliberately retries transient failures
                lastError = e;
            }

            long remainingNanos = deadline - System.nanoTime();
            if (remainingNanos <= 0) {
                break;
            }
            // Never sleep past the deadline: a poll interval longer than the remaining budget
            // used to burn the whole interval and then report a timeout without looking again.
            long sleepMs = Math.min(pollInterval.toMillis(), TimeUnit.NANOSECONDS.toMillis(remainingNanos) + 1);
            try {
                Thread.sleep(Math.max(0, sleepMs));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Polling interrupted", e);
            }
        }

        throw timeoutError(timeout, description, attempts, lastError);
    }

    private static AssertionError timeoutError(Duration timeout, @Nullable String description,
                                               int attempts, @Nullable Exception lastError) {
        StringBuilder message = new StringBuilder("Condition not met within ")
                .append(timeout.toMillis()).append(" ms");
        if (description != null && !description.isBlank()) {
            message.append(" (").append(description).append(')');
        }
        message.append(" after ").append(attempts).append(" evaluation(s)");
        if (lastError != null) {
            message.append("; last evaluation threw ")
                   .append(lastError.getClass().getName()).append(": ").append(lastError.getMessage());
        }
        return lastError == null
                ? new AssertionError(message.toString())
                : new AssertionError(message.toString(), lastError);
    }

    /**
     * Captures the result or exception of a CompletableFuture non-blockingly,
     * making it available for later assertions without blocking the current thread.
     *
     * @param future the future to observe (non-null)
     * @param <T>    the future's result type
     * @return a {@link FutureCapture} that records the future's outcome as it completes
     */
    public static <T> FutureCapture<T> capture(CompletableFuture<T> future) {
        return new FutureCapture<>(future);
    }

    /**
     * Captures the outcome of any {@link CompletionStage}, so callers holding the interface
     * type do not have to convert before observing it.
     *
     * @param stage the stage to observe (non-null)
     * @param <T>   the stage's result type
     * @return a {@link FutureCapture} that records the stage's outcome as it completes
     * @throws IllegalArgumentException if {@code stage} is null
     * @since 1.9.0
     */
    public static <T> FutureCapture<T> capture(CompletionStage<T> stage) {
        if (stage == null) throw new IllegalArgumentException("stage must not be null");
        return new FutureCapture<>(stage.toCompletableFuture());
    }

    /**
     * Observes a {@link CompletableFuture} non-blockingly, recording its result or
     * exception as soon as it completes so later assertions can inspect it without
     * blocking. Obtain an instance via {@link #capture(CompletableFuture)}.
     *
     * @param <T> the future's result type
     */
    public static class FutureCapture<T> {
        private final CompletableFuture<T> future;
        private final AtomicReference<T> result = new AtomicReference<>();
        private final AtomicReference<Throwable> error = new AtomicReference<>();
        private volatile boolean complete = false;

        /**
         * Registers a completion callback on {@code future} so its result or exception
         * is captured as soon as it completes.
         *
         * @param future the future to observe (non-null)
         */
        @SuppressFBWarnings("EI_EXPOSE_REP2")
        @SuppressWarnings("FutureReturnValueIgnored")
        public FutureCapture(CompletableFuture<T> future) {
            this.future = future;
            // The one place the outcome is recorded (#1502). A failure a stage recorded wrapped in a
            // CompletionException, as supplyAsync records what its supplier threw, is unwrapped
            // here, as get() unwraps it, so the capture reports the same exception however and
            // whenever it is read.
            future.whenComplete((res, err) -> {
                result.set(res);
                error.set(err instanceof CompletionException wrapped && wrapped.getCause() != null
                        ? wrapped.getCause() : err);
                complete = true;
            });
        }

        /**
         * Blocks until the observed future completes, or throws if {@code timeout} elapses first.
         * A future that failed, including one that was cancelled, has completed: it is captured as
         * failed, with a cancellation as a {@link CancellationException} in {@link #getError()},
         * and this method returns normally (#1251).
         *
         * @param timeout maximum time to wait
         * @throws AssertionError if the future does not complete within {@code timeout},
         *                        or if the waiting thread is interrupted
         */
        public void awaitDone(Duration timeout) {
            try {
                future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                throw new AssertionError(
                        "Future did not complete within " + timeout.toMillis() + " ms", e);
            } catch (ExecutionException | CancellationException e) { // NOPMD EmptyCatchBlock - the outcome is the callback's
                // The future completed exceptionally. The completion callback records it, and this
                // method waits for the callback below: writing it here as well raced the callback,
                // and the last writer decided which exception the capture reported (#1502).
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Polling interrupted", e);
            }

            awaitUntil(() -> complete, timeout, Duration.ofMillis(1), "future completion callback");
        }

        /**
         * Get result.
         *
         * @return the future's resolved value, or {@code null} if it has not completed
         *         successfully yet (or completed exceptionally)
         */
        public @Nullable T getResult() { return result.get(); }

        /**
         * Get error.
         *
         * @return the exception the future completed with, or {@code null} if it has not
         *         completed exceptionally; a {@link CancellationException} for a cancelled
         *         future, or for a dependent stage whose source was cancelled
         */
        public @Nullable Throwable getError() { return error.get(); }

        /**
         * Is complete.
         *
         * @return {@code true} once the observed future has completed, successfully or not
         */
        public boolean isComplete() { return complete; }

        /**
         * Whether the future completed with a value. A future resolved to {@code null} counts
         * as a success, which {@link #getResult()} alone cannot express.
         *
         * @return {@code true} if the future has completed without an exception
         * @since 1.9.0
         */
        public boolean isSuccess() { return complete && error.get() == null; }

        /**
         * Whether the future completed with an exception.
         *
         * @return {@code true} if the future has completed exceptionally
         * @since 1.9.0
         */
        public boolean isFailed() { return complete && error.get() != null; }

        /**
         * Returns the captured value, or fails the test with the reason it is unavailable.
         *
         * <p>{@link #getResult()} returns {@code null} for "still running", "failed" and
         * "completed with null" alike; this method separates the three so a test asserting on
         * the value does not have to.
         *
         * @return the future's resolved value (which may itself be {@code null})
         * @throws AssertionError if the future has not completed, or completed exceptionally —
         *                        in which case the failure is attached as the cause
         * @since 1.9.0
         */
        public @Nullable T requireResult() {
            Throwable failure = error.get();
            if (failure != null) {
                throw new AssertionError("Future completed exceptionally: " + failure, failure);
            }
            if (!complete) {
                throw new AssertionError("Future has not completed; call awaitDone(...) first");
            }
            return result.get();
        }
    }

    /**
     * A disruption {@link #assertDeliveryRecovers} runs between its two deliveries: a cut
     * connection, a restarted server, a failover.
     *
     * @since 1.15.2
     */
    @API(status = Status.EXPERIMENTAL, since = "1.15.2")
    @FunctionalInterface
    public interface Disruption {
        /**
         * Disrupts the system, and returns once it should be able to deliver again: after the
         * client has reconnected, for example.
         *
         * @throws Exception if the disruption itself fails, which fails the check
         */
        @SuppressFBWarnings(value = "THROWS_METHOD_THROWS_CLAUSE_BASIC_EXCEPTION",
                justification = "the caller's own client and server calls run here, as in a Callable; any exception fails the check")
        void apply() throws Exception;
    }

    /**
     * One delivery {@link #assertDeliveryRecovers} times: it sends something and says how to see
     * it arrive.
     *
     * @since 1.15.2
     */
    @API(status = Status.EXPERIMENTAL, since = "1.15.2")
    @FunctionalInterface
    public interface Delivery {
        /**
         * Sends delivery {@code phase} and returns the check that is true once it has arrived.
         *
         * @param phase 0 for the delivery before the disruption, 1 for the one after it, so each can
         *              carry its own payload
         * @return polled until it returns {@code true}; an exception it throws counts as not yet
         * @throws Exception if the delivery cannot be sent, which fails the check
         */
        @SuppressFBWarnings(value = "THROWS_METHOD_THROWS_CLAUSE_BASIC_EXCEPTION",
                justification = "the caller's own client and server calls run here, as in a Callable; any exception fails the check")
        Callable<Boolean> send(int phase) throws Exception;
    }

    /**
     * Fails when a delivery made after a disruption takes longer than {@code bound}, the case where
     * work queued for a connection outlives it and a later delivery waits behind it (#1948).
     *
     * <p>Times one delivery before the disruption, runs the disruption, then times one after it.
     * Each is timed from the start of its send until its check returns {@code true}, polled every
     * 5 ms, and polled for at most ten times {@code bound}, so a late delivery is measured, not only
     * flagged. A send or a check that blocks is not cut short: keep both quick, and let the check
     * return {@code false} until the delivery is there.
     * The failure names both times, so a delay the disruption caused reads apart from a system that
     * is slow anyway. When the delivery before the disruption is already over the bound, the check
     * fails without running the disruption, since the bound would then measure nothing.
     *
     * @param what       what is delivered, for the failure message, e.g. {@code "the event"}
     * @param bound      the longest a delivery may take, before or after the disruption, from 1 ms
     *                   to 1 day; milliseconds are the unit
     * @param disruption what happens between the two deliveries
     * @param delivery   sends delivery 0 (before) or 1 (after) and returns how to see it arrive
     * @return how long the delivery after the disruption took
     * @throws IllegalArgumentException if an argument is null, the bound is under 1 ms or over a
     *                                  day, or {@code delivery} returns a null check
     * @throws AssertionError           if either delivery takes longer than {@code bound}, never
     *                                  arrives, cannot be sent, the disruption throws, or the
     *                                  calling thread is interrupted
     * @since 1.15.2
     */
    @API(status = Status.EXPERIMENTAL, since = "1.15.2")
    public static Duration assertDeliveryRecovers(String what, Duration bound, Disruption disruption,
                                                  Delivery delivery) {
        if (what == null) throw new IllegalArgumentException("what must not be null");
        if (bound == null || bound.compareTo(Duration.ofMillis(1)) < 0 || bound.compareTo(MAX_DELIVERY_BOUND) > 0) {
            throw new IllegalArgumentException("bound must be from 1 ms to " + MAX_DELIVERY_BOUND.toDays()
                    + " days, was " + bound);
        }
        if (disruption == null) throw new IllegalArgumentException("disruption must not be null");
        if (delivery == null) throw new IllegalArgumentException("delivery must not be null");
        long boundMillis = bound.toMillis();
        long giveUpMillis = boundMillis * 10;
        String before = what + " sent before the disruption";
        long beforeMillis = timeDelivery(delivery, 0, giveUpMillis, before, "");
        if (beforeMillis > boundMillis) {
            throw new AssertionError(before + " arrived after " + beforeMillis + " ms, already over the bound of "
                    + boundMillis + " ms, so the bound cannot tell what the disruption did; raise it");
        }
        try {
            disruption.apply();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted during the disruption", e);
        } catch (Exception e) {
            throw new AssertionError("the disruption threw " + e, e);
        }
        String after = what + " sent after the disruption";
        long afterMillis = timeDelivery(delivery, 1, giveUpMillis, after,
                "; sent before the disruption it arrived after " + beforeMillis + " ms");
        if (afterMillis > boundMillis) {
            throw new AssertionError(after + " arrived after " + afterMillis + " ms, over the bound of " + boundMillis
                    + " ms; sent before the disruption it arrived after " + beforeMillis + " ms");
        }
        return Duration.ofMillis(afterMillis);
    }

    /**
     * Sends one delivery and returns the milliseconds until it arrived, or fails past
     * {@code giveUpMillis} with {@code context} appended to the message.
     */
    private static long timeDelivery(Delivery delivery, int phase, long giveUpMillis, String label, String context) {
        long start = System.nanoTime();
        Callable<Boolean> arrived;
        try {
            arrived = delivery.send(phase);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(label + " was interrupted while sending", e);
        } catch (Exception e) {
            throw new AssertionError(label + " could not be sent: " + e + context, e);
        }
        if (arrived == null) {
            throw new IllegalArgumentException("delivery " + phase + " returned no arrival check");
        }
        long giveUpNanos = TimeUnit.MILLISECONDS.toNanos(giveUpMillis);
        Exception last = null;
        while (true) {
            try {
                if (Boolean.TRUE.equals(arrived.call())) {
                    return (System.nanoTime() - start) / 1_000_000;
                }
                last = null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(label + " was interrupted while waiting", e);
            } catch (Exception e) {
                last = e;
            }
            long left = giveUpNanos - (System.nanoTime() - start);
            if (left <= 0) {
                throw new AssertionError(label + " did not arrive within " + giveUpMillis + " ms"
                        + (last == null ? "" : ", its check last threw " + last) + context, last);
            }
            try {
                TimeUnit.NANOSECONDS.sleep(Math.min(left, TimeUnit.MILLISECONDS.toNanos(5)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(label + " was interrupted while waiting", e);
            }
        }
    }

    /**
     * Fails when a count keeps growing instead of settling: a client that reconnects again and again, a
     * message that is redelivered without end (#1951). One disruption costs a few reconnects or
     * redeliveries; a loop costs one more for as long as you look.
     *
     * <p>Call it after the disruption. The count is read every 5 ms until it has stayed the same for
     * {@code quiet}, which passes, or until {@code within} has gone by, which fails and says how often it
     * changed. Take {@code quiet} longer than one turn of the loop you fear, or the pause between two
     * turns passes for the end.
     *
     * <pre>{@code
     * link.cut();
     * AsyncAssert.assertSettles("reconnects", link::connections, Duration.ofSeconds(5), Duration.ofSeconds(60));
     * }</pre>
     *
     * @param what   what is counted, for the failure message, e.g. {@code "reconnects"}
     * @param count  reads the count so far, quickly and from any thread
     * @param quiet  how long it must stay the same, from 1 ms
     * @param within how long it may take to get there, {@code quiet} included, up to 1 day
     * @return how much the count changed before it settled
     * @throws IllegalArgumentException if an argument is null, {@code quiet} is under 1 ms or longer than
     *                                  {@code within}, or {@code within} is over a day
     * @throws AssertionError           if the count has not settled in time, or the calling thread is
     *                                  interrupted
     * @since 1.17.0
     */
    @API(status = Status.EXPERIMENTAL, since = "1.17.0")
    public static long assertSettles(String what, LongSupplier count, Duration quiet, Duration within) {
        if (what == null) throw new IllegalArgumentException("what must not be null");
        if (count == null) throw new IllegalArgumentException("count must not be null");
        if (quiet == null || quiet.compareTo(Duration.ofMillis(1)) < 0) {
            throw new IllegalArgumentException("quiet must be 1 ms or longer, was " + quiet);
        }
        if (within == null || within.compareTo(quiet) < 0 || within.compareTo(MAX_DELIVERY_BOUND) > 0) {
            throw new IllegalArgumentException("within must be from quiet to " + MAX_DELIVERY_BOUND.toDays()
                    + " days, was " + within);
        }
        long first = count.getAsLong();
        long latest = first;
        long start = System.nanoTime();
        long changedAt = start;
        long longestQuiet = 0;
        int changes = 0;
        while (true) {
            long seen = count.getAsLong();
            long now = System.nanoTime();
            longestQuiet = Math.max(longestQuiet, now - changedAt);
            if (seen != latest) {
                latest = seen;
                changedAt = now;
                changes++;
            } else if (now - changedAt >= quiet.toNanos()) {
                return latest - first;
            }
            if (now - start >= within.toNanos()) {
                throw new AssertionError(what + " did not settle within " + within.toMillis() + " ms: from " + first
                        + " to " + latest + ", still changing after " + changes + " changes, never the same for "
                        + quiet.toMillis() + " ms (longest " + longestQuiet / 1_000_000 + " ms)");
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting for " + what + " to settle", e);
            }
        }
    }

    /**
     * Blocks until the given async chain completes (or fails) and unwraps the
     * usual {@link ExecutionException} wrapper so that user assertions inside the
     * chain surface as the original exception type.
     *
     * <p>Designed for use inside {@code @AsyncTest} method bodies that exercise
     * async APIs:
     * <pre>{@code
     * @AsyncTest
     * void hammer_async_pipeline() {
     *     CompletableFuture<String> result = service.processAsync(input);
     *     String value = AsyncAssert.awaitAsync(result, Duration.ofSeconds(5));
     *     assertEquals("ok", value);
     * }
     * }</pre>
     *
     * <p>JUnit Jupiter requires {@code @TestTemplate}/{@code @AsyncTest} methods
     * to return {@code void}, so returning a {@code CompletableFuture} from the
     * test body is not an option — this helper is the supported way to await
     * an async chain from inside the body.
     *
     * @param stage   the async chain to await (non-null)
     * @param timeout maximum time to wait
     * @param <T>     the chain's result type
     * @return the resolved value, or throws on failure / timeout
     * @since 1.6.0
     */
    @SuppressWarnings("PMD.PreserveStackTrace") // cause is already the unwrapped original; re-throwing it preserves the trace
    public static <T> T awaitAsync(CompletionStage<T> stage, Duration timeout) {
        if (stage == null) throw new IllegalArgumentException("stage must not be null");
        if (timeout == null) throw new IllegalArgumentException("timeout must not be null");
        try {
            return stage.toCompletableFuture()
                    .get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new AssertionError(
                    "Async stage did not complete within " + timeout.toMillis() + " ms", e);
        } catch (ExecutionException e) {
            Throwable cause = (e.getCause() != null) ? e.getCause() : e;
            if (cause instanceof RuntimeException re) throw re;
            if (cause instanceof Error err) throw err;
            throw new AssertionError("Async stage failed: " + cause.getMessage(), cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while awaiting async stage", e);
        }
    }
}
