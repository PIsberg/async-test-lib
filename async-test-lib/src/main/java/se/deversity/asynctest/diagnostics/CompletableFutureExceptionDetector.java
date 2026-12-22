package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import java.time.Instant;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;

/**
 * Detects exception handling issues in CompletableFuture chains.
 * 
 * Common CompletableFuture exception issues detected:
 * - Unhandled exceptions: CompletableFuture completes exceptionally without exception handler
 * - Swallowed exceptions: Exceptions caught but not propagated or logged
 * - Missing .exceptionally() or .handle() in async chains
 * - get()/join() called without proper exception handling
 * 
 * Usage:
 * <pre>{@code
 * @AsyncTest(threads = 4, includes = DetectorType.COMPLETABLE_FUTURE_EXCEPTIONS)
 * void testCompletableFuture() {
 *     CompletableFuture<String> future = CompletableFuture.supplyAsync(() -> {
 *         AsyncTestContext.completableFutureExceptionDetector()
 *             .recordFutureCreated(future, "async-task");
 *         return "result";
 *     });
 *     
 *     // Register exception handler
 *     future.exceptionally(ex -> {
 *         AsyncTestContext.completableFutureExceptionDetector()
 *             .recordExceptionHandled(future, "async-task", ex);
 *         return "default";
 *     });
 *     
 *     // Or track get/join calls
 *     try {
 *         future.join();
 *         AsyncTestContext.completableFutureExceptionDetector()
 *             .recordFutureCompleted(future, "async-task", true);
 *     } catch (Exception e) {
 *         AsyncTestContext.completableFutureExceptionDetector()
 *             .recordFutureCompleted(future, "async-task", false);
 *     }
 * }
 * }</pre>
 */
public class CompletableFutureExceptionDetector extends AbstractInstanceDetector<CompletableFutureExceptionDetector.FutureState> {

    /** How old, in milliseconds, an incomplete future without a handler must be to be reported (#756). */
    private static final long MISSING_HANDLER_AGE_THRESHOLD_MS = 100;

    static final class FutureState {
        final String name;
        final long createdTime = System.nanoTime();
        final long creatorThreadId = Thread.currentThread().threadId();
        volatile boolean exceptionHandlerRegistered = false;
        volatile boolean completed = false;
        volatile boolean completedExceptionally = false;
        volatile @Nullable Exception lastException = null;
        final AtomicInteger getJoinCalls = new AtomicInteger(0);

        FutureState(String name) {
            this.name = name;
        }
    }

    @Override
    FutureState newState(Object instance, String label) {
        return new FutureState(label);
    }

    private volatile boolean enabled = true;

    /** How many discarded futures one run keeps; later ones are counted and not judged. */
    static final int MAX_DISCARDED = 4_096;

    /** A root future its caller dropped, and the thread that did. */
    private record Discarded(Future<?> future, String threadLabel, String call, @Nullable String callSite) { }

    private final Queue<Discarded> discarded = new ConcurrentLinkedQueue<>();
    private final AtomicInteger discardedCount = new AtomicInteger();

    /**
     * Records a root future its caller discarded at the call that created it, which the agent sees
     * as the {@code POP} after a woven {@code supplyAsync} or {@code runAsync}.
     *
     * <p>Nothing can register a handler on, join or get a future nobody holds, so a failure of its
     * task reaches nobody. Whether it failed is read from the future at {@link #analyze()}: a task
     * that succeeded, or has not finished, is not reported. Only a root is fed this way; a dropped
     * dependent stage may fail only because its source did, and the source may have been observed.
     *
     * @param future the discarded future (null-safe)
     * @param thread the thread that discarded it (null-safe)
     * @param call   the call that created it, for the report
     * @since 1.13.2
     */
    public void recordDiscarded(Future<?> future, Thread thread, String call) {
        recordDiscarded(future, thread, call, null);
    }

    /**
     * Internal: {@link #recordDiscarded(Future, Thread, String)} with the place of the woven call (#1828).
     *
     * @param future   the discarded future (null-safe)
     * @param thread   the thread that discarded it (null-safe)
     * @param call     the call that created it, for the report
     * @param callSite where the call is, as the agent wove it, or {@code null}
     * @since 1.17.0
     */
    public void recordDiscarded(Future<?> future, Thread thread, String call, @Nullable String callSite) {
        if (future == null || thread == null || discardedCount.incrementAndGet() > MAX_DISCARDED) {
            return;
        }
        discarded.add(new Discarded(future, ReportSections.threadLabel(thread), call, callSite));
    }

    /** {@return the failure {@code future} completed with, or {@code null} if it has not failed} */
    private static @Nullable Throwable failureOf(Future<?> future) {
        try {
            return future.isDone() && future.state() == Future.State.FAILED
                    ? future.exceptionNow() : null;
        } catch (RuntimeException unreadable) { // NOPMD AvoidCatchingGenericException - a third-party Future's state() may throw anything
            return null;
        }
    }

    /**
     * Register a CompletableFuture for monitoring.
     * 
     * @param future the CompletableFuture to monitor
     * @param name a descriptive name for reporting
     */
    public void recordFutureCreated(CompletableFuture<?> future, String name) {
        if (!enabled || future == null) {
            return;
        }
        // computeIfAbsent, not put: re-declaring a future already tracked would discard whether
        // a handler had been registered on it, which is the whole finding.
        stateFor(future, name, "future");
    }

    /**
     * Record that an exception handler was registered for a CompletableFuture.
     * 
     * @param future the CompletableFuture
     * @param name the future name (should match registration)
     * @param exception the exception that was handled
     */
    public void recordExceptionHandled(CompletableFuture<?> future, String name, Throwable exception) {
        if (!enabled || future == null) {
            return;
        }
        FutureState state = trackedState(future);
        if (state != null) {
            state.exceptionHandlerRegistered = true;
            state.lastException = exception instanceof Exception e ? e : new Exception(exception);
        }
    }

    /**
     * Record that a CompletableFuture completed (normally or exceptionally).
     * 
     * @param future the CompletableFuture
     * @param name the future name (should match registration)
     * @param success true if completed normally, false if completed exceptionally
     */
    public void recordFutureCompleted(CompletableFuture<?> future, String name, boolean success) {
        if (!enabled || future == null) {
            return;
        }
        FutureState state = trackedState(future);
        if (state != null) {
            state.completed = true;
            state.completedExceptionally = !success;
        }
    }

    /**
     * Record a get() or join() call on a CompletableFuture.
     * 
     * @param future the CompletableFuture
     * @param name the future name (should match registration)
     * @param threwException true if get/join threw an exception
     */
    public void recordGetJoinCall(CompletableFuture<?> future, String name, boolean threwException) {
        if (!enabled || future == null) {
            return;
        }
        FutureState state = trackedState(future);
        if (state != null) {
            state.getJoinCalls.incrementAndGet();
            if (threwException) {
                state.completedExceptionally = true;
            }
        }
    }

    /**
     * Analyze CompletableFuture usage for exception handling issues.
     * 
     * @return a report of detected issues
     */
    public CompletableFutureExceptionReport analyze() {
        CompletableFutureExceptionReport report = new CompletableFutureExceptionReport();
        report.enabled = enabled;

        for (FutureState state : states()) {
            // Check for unhandled exceptions
            if (state.completedExceptionally && !state.exceptionHandlerRegistered) {
                report.unhandledExceptions.add(String.format(
                    "%s: completed exceptionally without exception handler",
                    state.name));
            }

            // Check for futures without any exception handler registered
            if (!state.completed && !state.exceptionHandlerRegistered) {
                long ageMs = (System.nanoTime() - state.createdTime) / 1_000_000;
                if (ageMs > MISSING_HANDLER_AGE_THRESHOLD_MS) {
                    report.missingHandlers.add(String.format(
                        "%s: no exception handler registered (age: %dms, created by thread %d)",
                        state.name, ageMs, state.creatorThreadId));
                }
            }

            // Check for get/join without proper exception handling
            if (state.getJoinCalls.get() > 0 && state.completedExceptionally && state.lastException == null) {
                report.swallowedExceptions.add(String.format(
                    "%s: get/join called but exception not properly captured",
                    state.name));
            }

            // Track completion status
            if (state.completed) {
                report.completionStatus.put(state.name, 
                    state.completedExceptionally ? "exceptional" : "normal");
            }
        }

        for (Discarded d : discarded) {
            Throwable failure = failureOf(d.future());
            if (failure != null) {
                String finding = String.format(
                    "future returned by %s was discarded by thread '%s' and completed "
                        + "exceptionally with %s: %s — no handler, join or get can ever see it",
                    d.call(), d.threadLabel(), failure.getClass().getName(), failure.getMessage());
                report.unhandledExceptions.add(finding);
                report.calledAt.put(finding, CallSites.of(d.callSite()));
            }
        }

        if (report.hasIssues()) {
            // Stated here, never read back from the text, which holds names and messages of the test (#2259).
            IssueSeverity severity = IssueSeverity.HIGH;
            for (String finding : report.unhandledExceptions) {
                report.structuredViolations.add(new Violation("CompletableFutureExceptions", severity, finding,
                        report.calledAt.getOrDefault(finding, List.of()), Map.of(), Instant.now()));
            }
            for (String finding : report.missingHandlers) {
                report.structuredViolations.add(new Violation("CompletableFutureExceptions", severity,
                        finding, List.of(), Map.of(), Instant.now()));
            }
            for (String finding : report.swallowedExceptions) {
                report.structuredViolations.add(new Violation("CompletableFutureExceptions", severity,
                        finding, List.of(), Map.of(), Instant.now()));
            }
        }
        return DetectorFailurePolicy.checkedReport(this, report);
    }

    /**
     * Report class for CompletableFuture exception analysis.
     */
    public static class CompletableFutureExceptionReport {
        private boolean enabled = true;
        final List<String> unhandledExceptions = new ArrayList<>();
        /**
         * Where the call that created a dropped future is, when the agent said (#1828). Keyed by the finding's own
         * string object: two calls can fail with equal lines and be made in different places.
         */
        @SuppressWarnings("PMD.LooseCoupling") // identity on purpose, and declared so (Error Prone IdentityHashMapUsage)
        final java.util.IdentityHashMap<String, List<SiteCapture.Site>> calledAt = new java.util.IdentityHashMap<>();
        /** The findings as Violations, at the severity this detector states. */
        public final List<Violation> structuredViolations = new ArrayList<>();
        final List<String> missingHandlers = new ArrayList<>();
        final List<String> swallowedExceptions = new ArrayList<>();
        final Map<String, String> completionStatus = new ConcurrentHashMap<>();

        /**
         * Check if any issues were detected.
         *
         * @return {@code true} when this detector recorded something worth reporting
         */
        public boolean hasIssues() {
            return !unhandledExceptions.isEmpty() || !missingHandlers.isEmpty() || !swallowedExceptions.isEmpty();
        }

        @Override
        public String toString() {
            if (!enabled) {
                return "CompletableFutureExceptionReport: disabled";
            }

            StringBuilder sb = new StringBuilder();
            sb.append("COMPLETABLEFUTURE EXCEPTION ISSUES DETECTED:\n");

            if (!unhandledExceptions.isEmpty()) {
                sb.append("  Unhandled Exceptions:\n");
                for (String issue : unhandledExceptions) {
                    CallSites.print(sb, "    ", issue, "submitted", calledAt.get(issue));
                }
            }

            if (!missingHandlers.isEmpty()) {
                sb.append("  Missing Exception Handlers:\n");
                for (String issue : missingHandlers) {
                    sb.append("    - ").append(issue).append("\n");
                }
            }

            if (!swallowedExceptions.isEmpty()) {
                sb.append("  Swallowed Exceptions:\n");
                for (String issue : swallowedExceptions) {
                    sb.append("    - ").append(issue).append("\n");
                }
            }

            if (!completionStatus.isEmpty()) {
                sb.append("  Completion Status:\n");
                for (Map.Entry<String, String> entry : completionStatus.entrySet()) {
                    sb.append("    - ").append(entry.getKey()).append(": ").append(entry.getValue()).append("\n");
                }
            }

            if (!hasIssues()) {
                sb.append("  No issues detected.\n");
            }

            sb.append("""
  Why: An unhandled exception in a CompletableFuture stage causes the future to complete exceptionally.
       Without .exceptionally() or .handle(), calling get()/join() will throw a wrapping ExecutionException,
       and any downstream thenApply/thenCompose stages are silently skipped, leaving the chain in an
       incomplete state with no visible error.
  Fix:
    - Add .exceptionally(ex -> fallbackValue) to recover from errors in the chain
    - Use .handle((result, ex) -> ...) when you need to inspect both success and failure in one place
    - Call get() inside a try/catch ExecutionException so failures surface immediately\
""");
            return sb.toString();
        }
    }
}
