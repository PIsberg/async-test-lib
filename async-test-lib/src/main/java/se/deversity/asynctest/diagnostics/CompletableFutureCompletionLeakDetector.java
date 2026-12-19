package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import java.lang.ref.WeakReference;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Detects CompletableFuture instances that are created but never completed.
 *
 * <p>Uncompleted CompletableFutures are a common source of hangs and resource leaks:
 * <ul>
 *   <li>Created with {@code new CompletableFuture<>()} but never completed</li>
 *   <li>Returned from methods without completion guarantee</li>
 *   <li>Left pending when exception paths skip completion</li>
 *   <li>Completion called on wrong code path (e.g., only on success, not failure)</li>
 * </ul>
 *
 * <p>A future the test registers by name is reported whenever it stays pending. A future the agent saw
 * being built is reported only when something waits for it: a woven {@code get} met it
 * pending, a thread waits in it at the end, or a step is chained to it, or the method that built it
 * returned it to its caller (#1741), or a woven store left it in a JDK map (#1803), collection or queue
 * (#1854) that still holds it when the run ends. One that nothing waits for and that was never handed out cannot
 * leave anyone stuck. Code that builds a future before {@code putIfAbsent} and drops it when it loses
 * leaves many of those (#1735), and a loser stays silent even when a helper built and returned it. A
 * getter returning a future another method built does not count: a request's reply future is pending
 * until the reply comes. Nor does a future kept in a field, for the same reason, or one taken back
 * out of its map, collection or queue.
 *
 * <p><strong>Usage:</strong>
 * <pre>{@code
 * @AsyncTest(threads = 4, includes = DetectorType.COMPLETABLE_FUTURE_COMPLETION_LEAKS)
 * void testCompletableFuture() {
 *     CompletableFuture<String> future = new CompletableFuture<>();
 *
 *     // Track creation
 *     AsyncTestContext.completableFutureCompletionLeakDetector()
 *         .recordFutureCreated(future, "my-future");
 *
 *     // Track completion (call in all code paths!)
 *     try {
 *         String result = doWork();
 *         future.complete(result);
 *         AsyncTestContext.completableFutureCompletionLeakDetector()
 *             .recordFutureCompleted(future, "my-future");
 *     } catch (Exception e) {
 *         future.completeExceptionally(e);
 *         AsyncTestContext.completableFutureCompletionLeakDetector()
 *             .recordFutureCompleted(future, "my-future");
 *     }
 * }
 * }</pre>
 *
 * <p><strong>Report:</strong> Lists all uncompleted futures with:
 * <ul>
 *   <li>Name/identity hash</li>
 *   <li>Creation time</li>
 *   <li>Creating thread ID</li>
 *   <li>Stack trace at creation point</li>
 * </ul>
 *
 * @see CompletableFutureExceptionDetector
 */
public class CompletableFutureCompletionLeakDetector {

    /** Labels for objects the test gave no name, numbered per kind within this detector (#860). */
    private final UnnamedLabels unnamedLabels = new UnnamedLabels();

    private static class FutureState {
        volatile String name;
        final long createdTimeNanos = System.nanoTime();
        final long creatorThreadId = Thread.currentThread().threadId();
        final StackTraceElement[] creationStackTrace = Thread.currentThread().getStackTrace();
        /** Set when the test reports the completion; the future itself is asked as well. */
        volatile boolean completed;

        /** Whether the test registered it, or a woven wait met it pending; either way it counts. */
        volatile boolean wanted;

        /** The woven method that built it, when that method returns a future or {@code Object} (#1741, #1804). */
        volatile @Nullable String builtIn;

        /** Whether the method that built it returned it, and no {@code putIfAbsent} dropped it since. */
        volatile boolean returned;

        /** The map and key a woven store last put it under, or {@code null} if none did (#1803). */
        volatile @Nullable StoredAt storedAt;

        /** The collection or queue a woven store last put it in, weakly, or {@code null} (#1854). */
        volatile @Nullable WeakReference<Collection<?>> addedTo;

        FutureState(CompletableFuture<?> future, @Nullable String name, UnnamedLabels labels) {
            this.name = name != null ? name : labels.of(future, "future");
        }
    }

    /**
     * Where a woven store put a future: the map, weakly, and the key. A map the run let go of can no
     * longer hand the future to anyone.
     */
    private record StoredAt(WeakReference<Map<?, ?>> map, Object key) {

        /** {@return whether the map still holds {@code future} under the key} */
        @SuppressWarnings("ReferenceEquality") // the same future, not an equal one
        boolean stillHolds(CompletableFuture<?> future) {
            Map<?, ?> holder = map.get();
            if (holder == null) {
                return false;
            }
            try {
                return holder.get(key) == future; // NOPMD CompareObjectsWithEquals - the same future, not an equal one
            } catch (RuntimeException e) { // NOPMD AvoidCatchingGenericException - a map that refuses the read holds nothing we can tell
                return false;
            }
        }
    }

    private final Map<IdentityKey, FutureState> futures = new ConcurrentHashMap<>();
    private volatile boolean enabled = true;

    /**
     * Register a CompletableFuture for completion leak monitoring.
     *
     * @param future the CompletableFuture to monitor
     * @param name a descriptive name for reporting (e.g., "user-lookup-future"), or {@code null}
     *             for a numbered label
     */
    public void recordFutureCreated(CompletableFuture<?> future, @Nullable String name) {
        if (!enabled || future == null) {
            return;
        }
        FutureState state = futures.computeIfAbsent(new IdentityKey(future),
                key -> new FutureState(future, name, unnamedLabels));
        if (name != null) {
            state.name = name; // the agent may have seen it first, without a name
        }
        state.wanted = true;
    }

    /**
     * Registers a future the agent saw being built (#1054). It counts as a leak only when something
     * waits for it, see {@link #recordObservedWait} (#1735).
     *
     * @param future the future the constructor built
     * @since 1.15.1
     */
    public void recordObservedFutureCreated(CompletableFuture<?> future) {
        if (!enabled || future == null) {
            return;
        }
        futures.computeIfAbsent(new IdentityKey(future), key -> new FutureState(future, null, unnamedLabels));
    }

    /**
     * Registers a future the agent saw being built in {@code site}, a method that returns a future
     * or {@code Object} (#1741, #1804). Counts as a leak when something waits for it, or when that same method returns it.
     *
     * @param future the future the constructor built
     * @param site   the method that built it
     * @since 1.15.1
     */
    public void recordObservedFutureCreated(CompletableFuture<?> future, String site) {
        if (!enabled || future == null) {
            return;
        }
        futures.computeIfAbsent(new IdentityKey(future), key -> new FutureState(future, null, unnamedLabels))
                .builtIn = site;
    }

    /**
     * Records that a woven method returned this future (#1741). When it is the method that built the
     * future, the caller was handed it: it counts as a leak if it stays pending, even with nothing
     * waiting for it, since the caller may never wait. A getter returning a future some other method
     * built says nothing, and a future never registered is ignored.
     *
     * @param future the future returned
     * @param site   the returning method
     * @since 1.15.1
     */
    public void recordObservedFutureReturned(CompletableFuture<?> future, String site) {
        if (!enabled || future == null) {
            return;
        }
        FutureState state = futures.get(new IdentityKey(future));
        if (state != null && site.equals(state.builtIn)) {
            state.returned = true;
        }
    }

    /**
     * Records that a woven store put this future into {@code map} under {@code key} (#1803). If the
     * map still holds it there, pending, when the run ends, it counts as a leak even with nothing
     * waiting for it: a request whose reply never came, which anyone who later asks for it waits on
     * forever. One taken back out, or replaced, says nothing. A future never registered is ignored.
     *
     * @param future the future stored
     * @param map    the map it went into, which must be a JDK map, since the check reads it again
     * @param key    the key it went in under
     * @since 1.15.1
     */
    public void recordObservedFutureStored(CompletableFuture<?> future, Map<?, ?> map, Object key) {
        if (!enabled || future == null) {
            return;
        }
        FutureState state = futures.get(new IdentityKey(future));
        if (state != null) {
            state.storedAt = new StoredAt(new WeakReference<>(map), key);
        }
    }

    /**
     * Records that a woven store is putting this future into {@code collection} (#1854). If it is still
     * there, pending, when the run ends, it counts as a leak even with nothing waiting for it, as one
     * left in a map does: a waiter queued for a turn that never came. One taken back out says nothing. A
     * future never registered is ignored.
     *
     * @param future     the future being stored
     * @param collection the collection or queue it goes into, which must be a JDK one, since the check
     *                   walks it
     * @since 1.17.0
     */
    public void recordObservedFutureAdded(CompletableFuture<?> future, Collection<?> collection) {
        if (!enabled || future == null) {
            return;
        }
        FutureState state = futures.get(new IdentityKey(future));
        if (state != null) {
            state.addedTo = new WeakReference<>(collection);
        }
    }

    /**
     * Records that this future was offered to {@code putIfAbsent} and lost (#1741): the map kept
     * another one, so a return from the method that built it no longer makes it count.
     *
     * @param future the future the map did not take
     * @since 1.15.1
     */
    public void recordObservedFutureDropped(CompletableFuture<?> future) {
        if (!enabled || future == null) {
            return;
        }
        FutureState state = futures.get(new IdentityKey(future));
        if (state != null) {
            state.returned = false;
        }
    }

    /**
     * Records that a woven {@code get} met this future pending, so someone depends on its completion
     * (#1735), even if that wait timed out since. A future that was never registered is ignored.
     *
     * @param future the future waited for
     * @since 1.15.1
     */
    public void recordObservedWait(CompletableFuture<?> future) {
        if (!enabled || future == null) {
            return;
        }
        FutureState state = futures.get(new IdentityKey(future));
        if (state != null) {
            state.wanted = true;
        }
    }

    /**
     * {@return whether a future is pending and something depends on it} The future counts the threads
     * waiting in it and the steps chained to it.
     *
     * @param contents what each collection holds, for one count
     */
    private static boolean isLeak(IdentityKey key, FutureState state, Contents contents) {
        CompletableFuture<?> future = (CompletableFuture<?>) key.referent();
        if (state.completed || future.isDone()) {
            return false;
        }
        StoredAt storedAt = state.storedAt;
        return state.wanted || state.returned || future.getNumberOfDependents() > 0
                || (storedAt != null && storedAt.stillHolds(future)) || contents.hold(state.addedTo, future);
    }

    /**
     * What the collections hold at the end of the run, by identity, read as the futures of one count ask,
     * so a queue of thousands of futures is walked once and not once for each (#1854).
     */
    private static final class Contents {

        // Declared as IdentityHashMap so no reader takes it for an equals map (Error Prone IdentityHashMapUsage).
        @SuppressWarnings("PMD.LooseCoupling")
        private final IdentityHashMap<Collection<?>, Set<Object>> read = new IdentityHashMap<>();

        /** {@return whether the collection behind {@code addedTo} still holds {@code element} itself} */
        boolean hold(@Nullable WeakReference<Collection<?>> addedTo, Object element) {
            Collection<?> collection = addedTo == null ? null : addedTo.get();
            return collection != null
                    && read.computeIfAbsent(collection, Contents::elementsOf).contains(element);
        }

        /** {@return the objects {@code collection} holds, or none when it cannot be walked} */
        private static Set<Object> elementsOf(Collection<?> collection) {
            Set<Object> elements = Collections.newSetFromMap(new IdentityHashMap<>());
            try {
                for (Object element : collection) {
                    elements.add(element);
                }
            } catch (RuntimeException e) { // NOPMD AvoidCatchingGenericException - a thread the run left behind still changes it
                elements.clear();
            }
            return elements;
        }
    }

    /**
     * Explicitly mark a CompletableFuture as completed.
     *
     * <p>Call this after {@code future.complete()}, {@code future.completeExceptionally()},
     * or {@code future.cancel()} to ensure accurate tracking.
     *
     * @param future the CompletableFuture that was completed
     * @param name the same name used in {@link #recordFutureCreated}
     */
    public void recordFutureCompleted(CompletableFuture<?> future, String name) {
        recordFutureCompleted(future, name, "explicit");
    }

    /**
     * Explicitly mark a CompletableFuture as completed with completion type.
     *
     * @param future the CompletableFuture that was completed
     * @param name the same name used in {@link #recordFutureCreated}
     * @param completionType type of completion ("complete", "completeExceptionally", "cancel")
     */
    public void recordFutureCompleted(CompletableFuture<?> future, String name, String completionType) {
        if (!enabled || future == null) {
            return;
        }
        IdentityKey identity = new IdentityKey(future);
        FutureState state = futures.get(identity);
        if (state != null) {
            state.completed = true;
        }
    }

    /**
     * Analyze for uncompleted CompletableFuture instances.
     *
     * @return report containing all leaked futures
     */
    public CompletionLeakReport analyze() {
        if (!enabled) {
            CompletionLeakReport report801 = new CompletionLeakReport(Collections.emptyList());
            report801.fillStructuredViolations();
            return DetectorFailurePolicy.checkedReport(this, report801);
        }

        List<LeakedFuture> leaked = new ArrayList<>();
        Contents contents = new Contents();
        for (Map.Entry<IdentityKey, FutureState> tracked : futures.entrySet()) {
            FutureState state = tracked.getValue();
            if (isLeak(tracked.getKey(), state, contents)) {
                long ageMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - state.createdTimeNanos);
                leaked.add(new LeakedFuture(
                    state.name,
                    state.creatorThreadId,
                    ageMillis,
                    state.creationStackTrace
                ));
            }
        }

        CompletionLeakReport report801 = new CompletionLeakReport(leaked);
        report801.fillStructuredViolations();
        return DetectorFailurePolicy.checkedReport(this, report801);
    }

    /**
     * Check if there are any completion leaks.
     *
     * @return true if uncompleted futures were detected
     */
    public boolean hasLeaks() {
        return enabled && getLeakCount() > 0;
    }

    /**
     * Get the count of uncompleted futures.
     *
     * @return number of leaked futures
     */
    public int getLeakCount() {
        int leaks = 0;
        Contents contents = new Contents();
        for (Map.Entry<IdentityKey, FutureState> tracked : futures.entrySet()) {
            if (isLeak(tracked.getKey(), tracked.getValue(), contents)) {
                leaks++;
            }
        }
        return leaks;
    }

    /**
     * Enable or disable monitoring.
     *
     * @param enabled true to enable, false to disable
     */
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    /**
     * Clear all tracked futures.
     *
     * <p>Useful for test cleanup between test methods.
     */
    public void clear() {
        futures.clear();
    }

    /**
     * Report of CompletableFuture completion leaks.
     */
    public static class CompletionLeakReport {
        private final List<LeakedFuture> leakedFutures;

        CompletionLeakReport(List<LeakedFuture> leakedFutures) {
            this.leakedFutures = leakedFutures;
        }

        /**
         * Returns all futures that were registered but never completed.
         *
         * @return list of leaked futures
         */
        public List<LeakedFuture> getLeakedFutures() {
            return Collections.unmodifiableList(leakedFutures);
        }

        /**
         * {@return whether this report should surface as a finding}
         *
         * <p>The canonical predicate the report path binds to ({@code DetectorRegistry.ifIssue}, and
         * until 1.13.0 the SPI bridge {@code LegacyDetectorAdapter}). Without it the bridge
         * adapter resolved {@code analyze()}, found no {@code hasIssues()} on the returned report,
         * and emitted an empty violation list on every call — leaving this detector registered,
         * addressable and structurally silent. Pinned by {@code DetectorFiringContractTest}.
         *
         * @since 1.9.2
         */
        public boolean hasIssues() {
            return hasLeaks();
        }

        /**
         * Indicates whether any uncompleted futures were detected.
         *
         * @return true if any leaks were detected
         */
        public boolean hasLeaks() {
            return !leakedFutures.isEmpty();
        }

        /**
         * Returns the number of futures that were never completed.
         *
         * @return number of leaked futures
         */
        public int getLeakCount() {
            return leakedFutures.size();
        }

        /** The findings as Violations, at the severity the text resolved to (#801). */
        public final List<Violation> structuredViolations = new ArrayList<>();

        /** Adds a Violation per finding, worded as its text line (#801); called once before the report is returned. */
        void fillStructuredViolations() {
            if (!hasIssues()) {
                return;
            }
            // The severity the failOn gate read from this text before #801: a marker in it,
            // else the value DetectorDefaultSeverity declared for the detector.
            IssueSeverity severity = IssueSeverity.markedIn(toString()).orElse(IssueSeverity.HIGH);
            for (LeakedFuture lf : leakedFutures) {
                structuredViolations.add(new Violation("CompletableFutureCompletionLeaks", severity,
                        lf.name + " (created by thread #" + lf.creatorThreadId + ", " + lf.ageMillis
                                + "ms ago) never completed",
                        List.of(), Map.of(), Instant.now()));
            }
        }

        @Override
        public String toString() {
            if (leakedFutures.isEmpty()) {
                return "CompletableFutureCompletionLeakReport: No leaks detected";
            }

            StringBuilder sb = new StringBuilder();
            sb.append(IssueSeverity.HIGH.format())
              .append(": ")
              .append(leakedFutures.size())
              .append(" uncompleted CompletableFuture(s) detected — any thread calling join() or get() on these will block forever; they will never be fulfilled unless explicitly completed or cancelled:\n");

            for (int i = 0; i < leakedFutures.size(); i++) {
                LeakedFuture lf = leakedFutures.get(i);
                sb.append("\n  [").append(i + 1).append("] ")
                  .append(lf.name)
                  .append("\n      Created by thread #").append(lf.creatorThreadId)
                  .append(" ").append(lf.ageMillis).append("ms ago");

                // Show top 5 stack frames from creation point
                List<StackTraceElement> frames = SiteCapture.userFrames(lf.creationStackTrace, 5);
                if (!frames.isEmpty()) {
                    sb.append("\n      Creation stack trace:");
                    for (StackTraceElement frame : frames) {
                        sb.append("\n        at ").append(frame);
                    }
                }
            }

            sb.append("\n\n  Possible causes:");
            sb.append("\n    - CompletableFuture created but never completed");
            sb.append("\n    - Exception path skipped completion (missing completeExceptionally)");
            sb.append("\n    - Completion called on wrong object instance");
            sb.append("\n    - Race condition: completion happens after test timeout");

            // Add learning content and auto-fix
            sb.append("\n\n").append("=".repeat(60));
            sb.append("\n").append(LearningContent.getCompletableFutureLeakExplanation());
            sb.append(AutoFix.getCompletableFutureLeakFix());
            sb.append("=".repeat(60));

            return sb.toString();
        }
    }

    /**
     * Represents a single leaked CompletableFuture.
     */
    public static class LeakedFuture {
        private final String name;
        private final long creatorThreadId;
        private final long ageMillis;
        private final StackTraceElement[] creationStackTrace;

        LeakedFuture(String name, long creatorThreadId, long ageMillis, StackTraceElement[] stackTrace) {
            this.name = name;
            this.creatorThreadId = creatorThreadId;
            this.ageMillis = ageMillis;
            this.creationStackTrace = stackTrace;
        }

        /**
         * Returns the descriptive name assigned at registration time.
         *
         * @return the descriptive name of the future
         */
        public @Nullable String getName() {
            return name;
        }

        /**
         * Returns the ID of the thread that created this future.
         *
         * @return thread ID that created the future
         */
        public long getCreatorThreadId() {
            return creatorThreadId;
        }

        /**
         * Returns the elapsed time since the future was registered.
         *
         * @return age in milliseconds since creation
         */
        public long getAgeMillis() {
            return ageMillis;
        }

        /**
         * Returns the stack trace captured when the future was registered.
         *
         * @return stack trace at creation point
         */
        public StackTraceElement[] getCreationStackTrace() {
            return creationStackTrace.clone();
        }

        @Override
        public String toString() {
            return String.format("LeakedFuture{name='%s', threadId=%d, age=%dms}",
                name, creatorThreadId, ageMillis);
        }
    }
}
