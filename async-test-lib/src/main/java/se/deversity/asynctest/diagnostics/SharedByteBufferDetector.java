package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Flags {@link java.nio.Buffer} / {@link java.nio.ByteBuffer} instances
 * whose position-mutating operations were performed by more than one thread.
 *
 * <p><strong>Why it matters.</strong> Every {@code Buffer} carries mutable
 * cursor state — {@code position}, {@code limit}, and {@code mark} — that is
 * advanced by relative operations: relative {@code get}/{@code put},
 * {@code flip()}, {@code rewind()}, {@code clear()}, {@code mark()}/
 * {@code reset()}, and the single-argument {@code position(int)}/
 * {@code limit(int)} setters. None of this is synchronized. When two threads
 * perform unsynchronized relative operations on the same instance concurrently, one thread's
 * {@code flip()} or {@code get()} silently moves the cursor out from under the
 * other, producing {@link java.nio.BufferUnderflowException} /
 * {@link java.nio.BufferOverflowException}, or — worse — no exception at all,
 * just interleaved bytes from two logical streams read as one.
 *
 * <p>Absolute operations ({@code get(int)}, {@code put(int, ...)}) do not
 * touch {@code position}/{@code limit}/{@code mark} and are safe to call
 * concurrently on a shared instance (module the backing storage itself
 * needing external synchronization for read/write races, which this detector
 * does not attempt to cover). This detector therefore only flags concurrent
 * <em>position-mutating</em> access; absolute-only access from many threads is
 * reported as context, never as a violation.
 *
 * <p>Synchronization awareness is partial. A position-mutating access recorded while the accessing
 * thread holds the buffer's own monitor - the {@code synchronized (buffer)} idiom - counts as
 * guarded, and a buffer whose every positional access was guarded produces no finding. A guard on
 * any other lock counts once the test declares it with {@code AsyncTestContext.holdingLock(...)} or
 * the agent sees it taken. A lock that was never declared is invisible and still fires; treat such
 * a finding as a prompt to verify the synchronization, or to give each thread its own view.
 *
 * <p>The safe pattern is to give each thread its own view via
 * {@code duplicate()} or {@code slice()} (independent position/limit/mark over
 * the same backing storage), to restrict concurrent callers to absolute
 * operations, or to guard the shared instance with external synchronization.
 *
 * <p>Usage:
 * <pre>{@code
 * var d = new SharedByteBufferDetector();
 * d.recordPositionalAccess(buffer, "flip");
 * d.recordAbsoluteAccess(buffer, "get(int)");
 * }</pre>
 *
 * @since 1.7.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER, note = "Per-instance state in ConcurrentHashMap with get-then-computeIfAbsent hot path; thread-id/name and operation sets are ConcurrentHashMap.newKeySet().")
@AITestDriven(
    framework = {AITestDriven.Framework.JUNIT_5},
    coverageGoal = 80,
    testLocation = "src/test/java/se/deversity/asynctest/diagnostics/SharedByteBufferDetectorTest.java"
)
public final class SharedByteBufferDetector extends AbstractInstanceDetector<SharedByteBufferDetector.State> {

    static final class State extends SelfGuard.TrackedInstance {
        final String label;
        final String kind;
        final Set<Long>   positionalThreadIds   = ConcurrentHashMap.newKeySet();
        final Set<String> positionalThreadNames = ConcurrentHashMap.newKeySet();
        final Set<String> positionalOperations  = ConcurrentHashMap.newKeySet();
        final Set<Long>   absoluteThreadIds     = ConcurrentHashMap.newKeySet();
        final Set<String> absoluteThreadNames   = ConcurrentHashMap.newKeySet();
        final Set<String> absoluteOperations    = ConcurrentHashMap.newKeySet();

        /** The thread that touched the buffer first, or 0 before anyone has (#1966). */
        final java.util.concurrent.atomic.AtomicLong firstThread = new java.util.concurrent.atomic.AtomicLong();

        /** Whether only that thread has touched it so far: the exclusive phase of a buffer being filled. */
        volatile boolean exclusive = true;

        State(String label, String kind) {
            this.label = label;
            this.kind = kind;
        }
    }

    @Override
    State newState(Object instance, String label) {
        return new State(label, instance.getClass().getSimpleName());
    }

    /**
     * Record a position-mutating access to a buffer instance — a relative
     * {@code get}/{@code put}, {@code flip()}, {@code rewind()},
     * {@code clear()}, {@code mark()}/{@code reset()}, or single-argument
     * {@code position(int)}/{@code limit(int)} call.
     *
     * @param buffer    the {@code java.nio.Buffer} (or subclass) instance (null-safe)
     * @param operation descriptive label of the operation (e.g. {@code "flip"}, may be {@code null})
     * @param thread    accessing thread
     */
    public void recordAccess(Object buffer, String operation, Thread thread) {
        if (buffer == null || thread == null) return;
        State s = resolve(buffer);
        notePositional(s, buffer, thread.threadId());
        SelfGuard.addThreadId(s.positionalThreadIds, thread.threadId());
        s.positionalThreadNames.add(thread.getName());
        s.positionalOperations.add(operation != null ? operation : "unknown");
    }

    /**
     * Record a position-mutating access to a buffer instance from the current thread.
     *
     * @param buffer    the {@code java.nio.Buffer} (or subclass) instance (null-safe)
     * @param operation descriptive label of the operation (may be {@code null})
     */
    public void recordPositionalAccess(Object buffer, String operation) {
        if (buffer == null) return;
        State s = resolve(buffer);
        Thread thread = Thread.currentThread();
        notePositional(s, buffer, thread.threadId());
        SelfGuard.addThreadId(s.positionalThreadIds, thread.threadId());
        s.positionalThreadNames.add(thread.getName());
        s.positionalOperations.add(operation != null ? operation : "unknown");
    }

    /**
     * Record an absolute (position-independent) access to a buffer instance —
     * {@code get(int)} or {@code put(int, ...)}. These do not mutate
     * {@code position}/{@code limit}/{@code mark} and are recorded only as
     * context for reports, never as a violation on their own.
     *
     * @param buffer    the {@code java.nio.Buffer} (or subclass) instance (null-safe)
     * @param operation descriptive label of the operation (e.g. {@code "get(int)"}, may be {@code null})
     */
    public void recordAbsoluteAccess(Object buffer, String operation) {
        if (buffer == null) return;
        State s = resolve(buffer);
        Thread thread = Thread.currentThread();
        SelfGuard.addThreadId(s.absoluteThreadIds, thread.threadId());
        s.absoluteThreadNames.add(thread.getName());
        s.absoluteOperations.add(operation != null ? operation : "unknown");
    }

    /**
     * Feeds the lock rules, leaving out what the first thread did while it was alone with the buffer.
     *
     * <p>A buffer is filled before it is published: by its creator, outside the lock every later user
     * takes. Counted as unguarded, that fill emptied the lock every other access agreed on, and a
     * correct hand-off through a synchronized method read as shared (#1966). So the first thread's
     * accesses wait until a second thread arrives. If that thread holds no lock of the buffer, the
     * first's accesses were not excused by anything and are counted then, as unguarded; if it holds
     * one, the exclusive phase ends there and only later accesses are judged. A first thread that goes
     * on using the buffer after that is judged like any other.
     */
    private static void notePositional(State s, Object buffer, long threadId) {
        long first = s.firstThread.get();
        if (first == 0L && s.firstThread.compareAndSet(0L, threadId)) {
            return;
        }
        first = s.firstThread.get();
        if (s.exclusive) {
            if (threadId == first) {
                return;
            }
            s.exclusive = false;
            if (HeldLocks.intersect(null, buffer, true).length == 0) {
                // Asked of the caller, as always: it holds nothing that guards the buffer, so the
                // first thread's accesses are as unguarded as this one.
                s.noteAccess(buffer, true, first);
            }
        }
        s.noteAccess(buffer);
    }

    private State resolve(Object buffer) {
        return stateFor(buffer, null);
    }
    /**
     * Analyses what has been recorded about the observation and builds the report for it.
     *
     * @return the findings this detector collected during the run
     */
    public Report analyze() {
        Report r = new Report();
        for (State s : states()) {
            if (s.positionalThreadIds.size() <= 1 || !s.sawUnguardedSharing()) continue;
            StringBuilder msg = new StringBuilder(String.format(
                    "%s '%s' had position-mutating operations (%s) performed by %d threads (%s) — "
                            + "java.nio.Buffer instances carry mutable position/limit/mark state that is not "
                            + "thread-safe; unsynchronized concurrent relative get/put, flip(), rewind(), clear(), mark()/reset(), "
                            + "or position(int)/limit(int) calls corrupt that state, causing "
                            + "BufferUnderflowException/BufferOverflowException or silently interleaved data"
                            + SelfGuard.REPORT_NOTE + ".",
                    s.kind,
                    s.label,
                    String.join(", ", s.positionalOperations),
                    s.positionalThreadIds.size(),
                    String.join(", ", s.positionalThreadNames)));
            if (!s.absoluteThreadIds.isEmpty()) {
                msg.append(String.format(
                        " Also observed absolute operations (%s) from %d thread(s) (%s), which do not "
                                + "touch position/limit/mark and are safe on their own.",
                        String.join(", ", s.absoluteOperations),
                        s.absoluteThreadIds.size(),
                        String.join(", ", s.absoluteThreadNames)));
            }
            r.violations.add(msg.toString());
            r.structuredViolations.add(new Violation(
                    "SharedByteBuffer",
                    IssueSeverity.HIGH,
                    msg.toString(),
                    List.of(),
                    Map.of(
                            "label", s.label,
                            "kind", s.kind,
                            "positionalThreadCount", s.positionalThreadIds.size(),
                            "positionalOperations", String.join(", ", s.positionalOperations),
                            "absoluteThreadCount", s.absoluteThreadIds.size()),
                    Instant.now()));
        }
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    public static final class Report {
        /** Findings as human-readable lines, for the text report. */
        public final List<String> violations = new ArrayList<>();
        /** The same findings as {@link se.deversity.asynctest.report.Violation} objects, for machine-readable reports. */
        public final List<Violation> structuredViolations = new ArrayList<>();

        /**
         * {@return whether there are issues}
         */
        public boolean hasIssues() { return !violations.isEmpty(); }

        @Override
        public String toString() {
            if (violations.isEmpty()) return "SHARED BYTE BUFFER — clean";
            StringBuilder sb = new StringBuilder("SHARED BYTE BUFFER DETECTED:\n");
            for (String v : violations) sb.append("  - ").append(v).append('\n');
            sb.append("  Fix:\n")
              .append("    - Give each thread its own view via duplicate() or slice() "
                      + "(independent position/limit/mark over the same backing storage).\n")
              .append("    - Or restrict concurrent callers to absolute get(int)/put(int, ...) operations.\n")
              .append("    - Or guard the shared instance with external synchronization.\n");
            return sb.toString();
        }
    }
}
