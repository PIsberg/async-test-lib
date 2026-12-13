package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks caught interrupts and whether they were restored or ignored.
 */
public class InterruptMonitor {

    private static class InterruptEvent {
        final long threadId;
        final String threadName;
        final String location;
        volatile boolean restored;

        InterruptEvent(long threadId, String threadName, String location, boolean restored) {
            this.threadId = threadId;
            this.threadName = threadName;
            this.location = location;
            this.restored = restored;
        }
    }

    private final List<InterruptEvent> interruptEvents = new ArrayList<>();
    private final Set<String> ignoredDescriptions = ConcurrentHashMap.newKeySet();
    private final Set<String> blockingWithoutHandling = ConcurrentHashMap.newKeySet();
    private volatile boolean enabled = true;
    /**
     * Records interrupt exception so it can be analysed at the end of the run.
     *
     * @param ex the interruption that ended the wait
     */
    public void recordInterruptException(InterruptedException ex) {
        if (!enabled) {
            return;
        }

        long threadId = Thread.currentThread().threadId();
        InterruptEvent event = new InterruptEvent(
            threadId,
            Thread.currentThread().getName(),
            inferCallSite(),
            Thread.currentThread().isInterrupted()
        );

        synchronized (interruptEvents) {
            interruptEvents.add(event);
        }
    }
    /**
     * Records interrupt restored so it can be analysed at the end of the run.
     */
    public void recordInterruptRestored() {
        if (!enabled) {
            return;
        }

        long threadId = Thread.currentThread().threadId();
        synchronized (interruptEvents) {
            for (int i = interruptEvents.size() - 1; i >= 0; i--) {
                InterruptEvent event = interruptEvents.get(i);
                if (event.threadId == threadId) {
                    event.restored = true;
                    break;
                }
            }
        }
    }
    /**
     * Records ignored exception so it can be analysed at the end of the run.
     *
     * @param description free text describing the event, shown in the report
     */
    public void recordIgnoredException(String description) {
        if (!enabled) {
            return;
        }

        ignoredDescriptions.add(String.format(
            "Thread %s (%d): ignored InterruptedException - %s",
            Thread.currentThread().getName(),
            Thread.currentThread().threadId(),
            description
        ));
    }
    /** The location strings the agent has handed over, so a method's every entry after the first costs one lookup. */
    private final Set<String> wovenLocations = ConcurrentHashMap.newKeySet();

    /**
     * Records swallowing handlers the agent found in a method that ran during the run: catches of
     * {@code InterruptedException} that neither rethrow nor restore the flag, judged from the
     * bytecode rather than from an interrupt that arrived. Each location is reported once.
     *
     * @param locations the handlers, {@code Owner.method:line} joined by commas (null-safe)
     * @since 1.13.2
     */
    public void recordSwallowingHandlers(String locations) {
        recordSwallowingHandlers(locations, true);
    }

    /**
     * {@link #recordSwallowingHandlers(String)}, saying whether the thread that entered the method
     * is one of the run's workers (#1612). On a thread a library started for itself an interrupt
     * is often that thread's stop command, so the finding is a prompt there, worded so; a location
     * seen on a worker is a fact wherever else it ran.
     *
     * @param locations the handlers, {@code Owner.method:line} joined by commas (null-safe)
     * @param onAWorker whether the entering thread is one of the run's workers
     * @since 1.15.0
     */
    public void recordSwallowingHandlers(String locations, boolean onAWorker) {
        if (!enabled || locations == null || !wovenLocations.add((onAWorker ? "w|" : "o|") + locations)) {
            return;
        }
        for (String location : locations.split(",", -1)) {
            if (onAWorker) {
                workerHandlerLocations.add(location);
            } else {
                ownThreadHandlerLocations.add(location);
            }
        }
    }

    /** Locations of handlers that restore the flag and go round their loop again, whose method ran (#2009). */
    private final Set<String> retryingHandlerLocations = ConcurrentHashMap.newKeySet();

    /** The comma-joined locations {@link #recordRetryingHandlers} has taken, so a repeat costs one lookup. */
    private final Set<String> retryingSeen = ConcurrentHashMap.newKeySet();

    /** Of those, the ones seen to restore twice in one call of their method, and the thread each did on. */
    private final Map<String, String> retriedHandlerLocations = new ConcurrentHashMap<>();

    /**
     * Records handlers the agent found in a method that ran during the run: catches of
     * {@code InterruptedException} that restore the flag and then go round their loop, back into
     * the call they caught from, with no {@code break}, {@code return} or {@code throw} (#2009).
     * With the flag set that call throws at once, so the rest of the loop is skipped and the method
     * may return a result built without it. A cleanup loop that should stop waiting does the same on
     * purpose, so the shape alone is a prompt.
     *
     * @param locations the handlers, {@code Owner.method:line} joined by commas (null-safe)
     * @since 1.15.2
     */
    public void recordRetryingHandlers(String locations) {
        if (!enabled || locations == null || !retryingSeen.add(locations)) {
            return;
        }
        for (String location : locations.split(",", -1)) {
            retryingHandlerLocations.add(location);
        }
    }

    /**
     * Records that a handler {@link #recordRetryingHandlers} named restored the flag a second time in
     * one call of its method: the call it went back into threw at once, as the restored flag makes it, and the
     * loop went on without that element (#2009). That is a fact about this run.
     *
     * @param location the handler, {@code Owner.method:line} (null-safe)
     * @param thread   the thread it ran on (null-safe)
     * @since 1.15.2
     */
    public void recordRetriedHandler(String location, Thread thread) {
        if (!enabled || location == null || thread == null) {
            return;
        }
        retriedHandlerLocations.putIfAbsent(location, thread.getName());
    }

    private static String retryingHandlerFinding(String location) {
        return String.format("The catch of InterruptedException at %s restores the interrupt flag and "
                + "goes round its loop, back into the call it caught from, with no break, return or "
                + "throw: with the flag set that call throws at once, so the rest of the loop is "
                + "skipped and the method can return a result built without it. If the loop is a "
                + "cleanup that should stop waiting, this is its policy; otherwise break, return or "
                + "throw after restoring the flag", location);
    }

    private static String retriedHandlerFinding(String location, String thread) {
        return String.format("The catch of InterruptedException at %s restored the interrupt flag, "
                + "went round its loop and restored it again in the same call on thread '%s': the call it "
                + "went back into threw at once, and the loop went on without that element, so the "
                + "method could return a short result as a success. Break, return or throw after "
                + "restoring the flag", location, thread);
    }

    /** Per loop that stopped on its own thread's interrupt, where the flag was set and the thread's name (#1964). */
    private final Map<String, String[]> ownInterruptLoopExits = new ConcurrentHashMap<>();

    /**
     * Records that a catch which leaves the loop around the call it caught from took an
     * interrupt this same thread had set itself, in code the loop ran (#1964). A loop that takes an
     * interrupt as its stop signal, as MBassador's dispatcher does, then ends with no stop asked
     * for, and the work it was there to do waits for ever. A prompt: the agent follows the flag only
     * through woven code, and a probe before each protected call catches a clear in unwoven code
     * only when it happened before that call, not one inside the blocking call itself or below a
     * woven callee with no loop-leaving catch of its own (#2117).
     *
     * @param loopExit the catch, {@code Owner.method:line} (null-safe)
     * @param setAt    where the thread set the flag, {@code Owner.method:line} (null-safe)
     * @param thread   the thread (null-safe)
     * @since 1.15.2
     */
    public void recordLoopStoppedByOwnInterrupt(String loopExit, String setAt, Thread thread) {
        if (!enabled || loopExit == null || setAt == null || thread == null) {
            return;
        }
        ownInterruptLoopExits.putIfAbsent(loopExit, new String[] {setAt, thread.getName()});
    }

    /**
     * Ends a set location that came through a stored reference to the thread rather than
     * {@code Thread.currentThread()} (#2098), so the finding can say that such a call is often the
     * loop's own shutdown.
     */
    public static final String THROUGH_A_REFERENCE = " (through a reference to the thread)";

    private static String ownInterruptLoopExitFinding(String loopExit, String setAt, String thread) {
        String finding = ownInterruptLoopExitText(loopExit, setAt, thread);
        return setAt.endsWith(THROUGH_A_REFERENCE)
                ? finding + ". The flag was set through a reference to the thread, as a shutdown() that "
                        + "interrupts its own dispatcher does: if that call is the loop's shutdown, the stop "
                        + "was asked for and this is no finding"
                : finding;
    }

    private static String ownInterruptLoopExitText(String loopExit, String setAt, String thread) {
        return String.format("The catch of InterruptedException at %s left its loop on thread '%s' "
                + "for an interrupt the thread set itself at %s: code the loop ran set the flag, and "
                + "the loop took it as its stop signal, so the thread stopped with no stop asked for "
                + "and the work it was there for waits. Clear the flag after each task "
                + "(Thread.interrupted()) unless the loop is stopping, or stop the loop with a flag "
                + "of its own", loopExit, thread, setAt);
    }

    /** Locations of swallowing handlers a run's worker entered (#1612). */
    private final Set<String> workerHandlerLocations = ConcurrentHashMap.newKeySet();

    /** Locations of swallowing handlers only a thread outside the run's workers entered so far (#1612). */
    private final Set<String> ownThreadHandlerLocations = ConcurrentHashMap.newKeySet();

    private static String workerHandlerFinding(String location) {
        return String.format("The catch of InterruptedException at %s neither rethrows it nor "
                + "restores the interrupt flag, and its method ran during the run, whether or not an "
                + "interrupt arrived", location);
    }

    private static String ownThreadHandlerFinding(String location) {
        return String.format("The catch of InterruptedException at %s neither rethrows it nor "
                + "restores the interrupt flag, and its method ran, whether or not an interrupt arrived, "
                + "on a thread that is not one of the run's workers: if that thread takes an interrupt "
                + "as its own stop or cancel command, this is its policy", location);
    }

    /**
     * Records blocking operation without interrupt handling so it can be analysed at the end of the run.
     *
     * @param operationName a label identifying the operation in the report
     */
    public void recordBlockingOperationWithoutInterruptHandling(String operationName) {
        if (!enabled) {
            return;
        }

        blockingWithoutHandling.add(String.format(
            "Thread %s (%d): blocking operation '%s' without interrupt handling",
            Thread.currentThread().getName(),
            Thread.currentThread().threadId(),
            operationName
        ));
    }

    private String inferCallSite() {
        StackTraceElement site = SiteCapture.firstUserFrame(Thread.currentThread().getStackTrace());
        return site != null ? site.toString() : "unknown";
    }
    /**
     * Analyses what has been recorded about interrupt handling and builds the report for it.
     *
     * @return the findings this detector collected during the run
     */
    public InterruptReport analyzeInterruptHandling() {
        InterruptReport report = new InterruptReport();

        synchronized (interruptEvents) {
            for (InterruptEvent event : interruptEvents) {
                if (!event.restored) {
                    report.ignoredInterrupts.add(String.format(
                        "Thread %s (%d): interrupt caught but not restored at %s",
                        event.threadName, event.threadId, event.location
                    ));
                }
            }
        }

        // Count only the interrupts this thread actually IGNORED. The counter this replaced
        // incremented on every catch, restored or not, so keying off it reported the
        // catch-and-restore idiom — the correct one, the one this detector's own fix advice
        // recommends — as "repeated ignored interrupts".
        Map<Long, Integer> ignoredPerThread = new HashMap<>();
        synchronized (interruptEvents) {
            for (InterruptEvent event : interruptEvents) {
                if (!event.restored) {
                    ignoredPerThread.merge(event.threadId, 1, Integer::sum);
                }
            }
        }

        for (Map.Entry<Long, Integer> entry : ignoredPerThread.entrySet()) {
            if (entry.getValue() > 1) {
                report.repeatedIgnoredInterrupts.add(String.format(
                    "Thread %d: swallowed InterruptedException %d times without restoring the flag",
                    entry.getKey(),
                    entry.getValue()
                ));
            }
        }

        report.ignoredInterrupts.addAll(ignoredDescriptions);
        for (String location : workerHandlerLocations) {
            String finding = workerHandlerFinding(location);
            report.ignoredInterrupts.add(finding);
            report.handlerFindings.add(finding);
        }
        for (String location : ownThreadHandlerLocations) {
            if (!workerHandlerLocations.contains(location)) {
                String finding = ownThreadHandlerFinding(location);
                report.ignoredInterrupts.add(finding);
                report.handlerFindings.add(finding);
                report.ownThreadFindings.add(finding);
            }
        }
        // One snapshot, so a handler that restores twice while this runs is in one loop or the other.
        Map<String, String> retried = Map.copyOf(retriedHandlerLocations);
        for (Map.Entry<String, String> twice : retried.entrySet()) {
            report.retryingHandlers.add(retriedHandlerFinding(twice.getKey(), twice.getValue()));
        }
        for (String location : retryingHandlerLocations) {
            if (!retried.containsKey(location)) {
                String finding = retryingHandlerFinding(location);
                report.retryingHandlers.add(finding);
                report.retryingPrompts.add(finding);
            }
        }
        for (Map.Entry<String, String[]> exit : Map.copyOf(ownInterruptLoopExits).entrySet()) {
            report.ownInterruptLoopExits.add(
                    ownInterruptLoopExitFinding(exit.getKey(), exit.getValue()[0], exit.getValue()[1]));
        }
        report.blockingWithoutHandling.addAll(blockingWithoutHandling);
        if (report.hasIssues()) {
            // The severity the failOn gate read from this text before #801: a marker in it,
            // else the value DetectorDefaultSeverity declared for the detector.
            IssueSeverity severity = IssueSeverity.markedIn(report.toString())
                    .orElse(IssueSeverity.HIGH);
            for (String finding : report.ignoredInterrupts) {
                report.structuredViolations.add(new Violation("InterruptMonitor", severity,
                        finding, List.of(), Map.of(), Instant.now()));
            }
            for (String finding : report.repeatedIgnoredInterrupts) {
                report.structuredViolations.add(new Violation("InterruptMonitor", severity,
                        finding, List.of(), Map.of(), Instant.now()));
            }
            for (String finding : report.retryingHandlers) {
                report.structuredViolations.add(new Violation("InterruptMonitor", severity,
                        finding, List.of(), Map.of(), Instant.now()));
            }
            for (String finding : report.ownInterruptLoopExits) {
                report.structuredViolations.add(new Violation("InterruptMonitor", severity,
                        finding, List.of(), Map.of(), Instant.now()));
            }
            for (String finding : report.blockingWithoutHandling) {
                report.structuredViolations.add(new Violation("InterruptMonitor", severity,
                        finding, List.of(), Map.of(), Instant.now()));
            }
        }
        return DetectorFailurePolicy.checkedReport(this, report);
    }

    /**
     * Standardized alias for {@link #analyzeInterruptHandling()}.
     *
     * @return the findings this detector collected during the run
     */
    public InterruptReport analyze() {
        return analyzeInterruptHandling();
    }
    /**
     * Clears recorded the observation so this instance can be reused for the next run.
     */
    public void reset() {
        synchronized (interruptEvents) {
            interruptEvents.clear();
        }
        ignoredDescriptions.clear();
        blockingWithoutHandling.clear();
        wovenLocations.clear();
        workerHandlerLocations.clear();
        ownThreadHandlerLocations.clear();
        retryingHandlerLocations.clear();
        retryingSeen.clear();
        retriedHandlerLocations.clear();
        ownInterruptLoopExits.clear();
    }
    /**
     * Disable.
     */
    public void disable() {
        enabled = false;
    }
    /**
     * Enable.
     */
    public void enable() {
        enabled = true;
    }

    public static class InterruptReport implements GradedFindings {
        /** Interrupts discarded without restoring the flag, and the catches that would discard one. */
        public final Set<String> ignoredInterrupts = new HashSet<>();
        /** Those of {@link #ignoredInterrupts} read from a catch's bytecode, with no interrupt seen (#1757). */
        final Set<String> handlerFindings = new HashSet<>();
        /** The ignored interrupts found on a thread outside the run's workers, a prompt each (#1612). */
        final Set<String> ownThreadFindings = new HashSet<>();
        /** Handlers that restore the flag and go round their loop into the call again (#2009). */
        final Set<String> retryingHandlers = new HashSet<>();
        /** Those of {@link #retryingHandlers} not seen to run twice in one call, a prompt each. */
        final Set<String> retryingPrompts = new HashSet<>();
        /** Loops that stopped on an interrupt their own thread set (#1964). */
        final Set<String> ownInterruptLoopExits = new HashSet<>();

        /**
         * One grade per finding, in the order {@link #toString()} lists them (#1612): a handler
         * entered on a thread outside the run's workers is a prompt, and so is a handler that
         * restores the flag and retries until it is seen to restore twice in one call (#2009), and
         * a loop stopped by an interrupt its own thread set (#1964), since the agent follows the
         * flag only through woven code; every other finding is the detector's fact.
         */
        @Override
        public List<GradedFindings.Grade> grades() {
            if (!hasIssues()) {
                return List.of();
            }
            IssueSeverity severity = IssueSeverity.markedIn(toString()).orElse(IssueSeverity.HIGH);
            List<GradedFindings.Grade> out = new ArrayList<>();
            for (String finding : repeatedIgnoredInterrupts) {
                out.add(new GradedFindings.Grade(severity, TrustTier.FACT, finding, DetectorTrust.Evidence.ASSERTED));
            }
            for (String finding : seenIgnored()) {
                out.add(new GradedFindings.Grade(severity, TrustTier.FACT, finding, DetectorTrust.Evidence.ASSERTED));
            }
            for (String finding : handlerFindings) {
                out.add(ownThreadFindings.contains(finding)
                        ? new GradedFindings.Grade(severity, TrustTier.PROMPT, finding, DetectorTrust.Evidence.HEURISTIC)
                        : new GradedFindings.Grade(severity, TrustTier.FACT, finding, DetectorTrust.Evidence.ASSERTED));
            }
            for (String finding : retryingHandlers) {
                out.add(retryingPrompts.contains(finding)
                        ? new GradedFindings.Grade(severity, TrustTier.PROMPT, finding, DetectorTrust.Evidence.HEURISTIC)
                        : new GradedFindings.Grade(severity, TrustTier.FACT, finding, DetectorTrust.Evidence.ASSERTED));
            }
            for (String finding : ownInterruptLoopExits) {
                // A prompt: a clear in unwoven code is seen only by the probe before the next
                // protected call, so a flag recorded as this thread's may still have been cleared
                // inside the blocking call before an outside stop (#2117).
                out.add(new GradedFindings.Grade(severity, TrustTier.PROMPT, finding, DetectorTrust.Evidence.HEURISTIC));
            }
            for (String finding : blockingWithoutHandling) {
                out.add(new GradedFindings.Grade(severity, TrustTier.FACT, finding, DetectorTrust.Evidence.ASSERTED));
            }
            return List.copyOf(out);
        }
        /** The findings as Violations, at the severity the text resolved to (#801). */
        public final List<Violation> structuredViolations = new ArrayList<>();
        /** Threads that ignored an interrupt more than once. */
        public final Set<String> repeatedIgnoredInterrupts = new HashSet<>();
        /** Blocking calls made without handling {@code InterruptedException}. */
        public final Set<String> blockingWithoutHandling = new HashSet<>();

        /**
         * {@return whether there are issues}
         */
        public boolean hasIssues() {
            return !ignoredInterrupts.isEmpty()
                || !repeatedIgnoredInterrupts.isEmpty()
                || !retryingHandlers.isEmpty()
                || !ownInterruptLoopExits.isEmpty()
                || !blockingWithoutHandling.isEmpty();
        }

        /** {@return the ignored interrupts a thread recorded, without the catches read from bytecode} */
        private List<String> seenIgnored() {
            return ignoredInterrupts.stream().filter(finding -> !handlerFindings.contains(finding)).toList();
        }

        @Override
        public String toString() {
            if (!hasIssues()) {
                return "No interrupt handling issues detected.";
            }

            StringBuilder sb = new StringBuilder("INTERRUPT HANDLING ISSUES DETECTED:\n");
            if (!repeatedIgnoredInterrupts.isEmpty()) {
                sb.append("\nRepeated ignored interrupts:\n");
                for (String interrupt : repeatedIgnoredInterrupts) {
                    sb.append("  - ").append(interrupt).append('\n');
                }
            }
            List<String> seen = seenIgnored();
            if (!seen.isEmpty()) {
                sb.append("\nIgnored interrupts:\n");
                for (String interrupt : seen) {
                    sb.append("  - ").append(interrupt).append('\n');
                }
            }
            if (!handlerFindings.isEmpty()) {
                sb.append("\nCatches that would ignore an interrupt:\n");
                for (String handler : handlerFindings) {
                    sb.append("  - ").append(handler).append('\n');
                }
            }
            if (!retryingHandlers.isEmpty()) {
                sb.append("\nCatches that restore the flag and retry the call it fails:\n");
                for (String handler : retryingHandlers) {
                    sb.append("  - ").append(handler).append('\n');
                }
            }
            if (!ownInterruptLoopExits.isEmpty()) {
                sb.append("\nLoops stopped by an interrupt their own thread set:\n");
                for (String exit : ownInterruptLoopExits) {
                    sb.append("  - ").append(exit).append('\n');
                }
            }
            if (!blockingWithoutHandling.isEmpty()) {
                sb.append("\nBlocking calls without interrupt handling:\n");
                for (String blocking : blockingWithoutHandling) {
                    sb.append("  - ").append(blocking).append('\n');
                }
            }
            if (!repeatedIgnoredInterrupts.isEmpty() || !ignoredInterrupts.isEmpty()
                    || !blockingWithoutHandling.isEmpty()) {
                sb.append("\nFix: propagate InterruptedException or restore status with Thread.currentThread().interrupt()");
            }
            if (!retryingHandlers.isEmpty()) {
                sb.append("\nFix for a catch that retries: break, return or throw after restoring the flag");
            }
            return sb.toString();
        }
    }
}
