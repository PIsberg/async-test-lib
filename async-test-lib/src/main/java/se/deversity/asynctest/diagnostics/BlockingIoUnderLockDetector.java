package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.CharArrayReader;
import java.io.CharArrayWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Detects blocking network, database, DNS or disk I/O made while the calling thread holds a lock
 * (#2170).
 *
 * <p>{@code synchronized (cache) { return httpClient.send(req, handler); }} makes every cache hit
 * wait behind a remote call, up to its socket timeout; {@code lock.lock(); stmt.executeQuery(...)}
 * serializes every thread on a database round trip. Nothing fails: the service just runs at the
 * speed of its slowest call, one caller at a time. {@code SLEEP_IN_LOCK} sees only
 * {@code Thread.sleep}, and the pool-blocking detectors ask which pool a blocking call runs on,
 * not what it holds. Since JEP 491 a virtual thread no longer pins in {@code synchronized}, so the
 * pinning detectors go quiet while the convoy stays.
 *
 * <p>Record each blocking call with {@link #recordBlockingIo(Object, String)}, naming the stream,
 * channel, client or statement it uses. The detector walks the calling thread's {@link HeldLocks}
 * set (the locks a test declared with {@code AsyncTestContext.holdingLock}, and with the agent
 * every woven {@code synchronized} block and {@code Lock} call) from the innermost lock outwards
 * and charges the call to the first one it can confirm against the lock itself:
 * {@code Thread.holdsLock} for a monitor, {@code isHeldByCurrentThread} for a {@code ReentrantLock},
 * the hold counts for a {@code ReentrantReadWriteLock}. {@link #recordBlockingIo(Object, Object,
 * String)} names the lock instead and confirms that one. A lock the thread does not hold is never
 * believed, so moving the call out of the lock silences it with the probe left in place.
 *
 * <p>Two findings, one per lock:
 * <ul>
 *   <li>{@code ioUnderSharedLock} ({@code HIGH}): two or more threads made blocking I/O under the
 *       lock, or a thread was queued on a {@code ReentrantLock} or {@code ReentrantReadWriteLock}
 *       while its holder did. Either way some thread waited for the I/O;</li>
 *   <li>{@code ioUnderLock} ({@code MEDIUM}): one thread made blocking I/O under a lock no other
 *       was seen waiting for: a convoy only when the lock is shared, which this run did not show.</li>
 * </ul>
 *
 * <p>It errs toward silence. In-memory targets ({@code ByteArrayInputStream},
 * {@code ByteArrayOutputStream}, {@code StringReader}, {@code StringWriter} and the char-array
 * pair) are not I/O. A stream's lock on itself, as {@code PrintStream} takes to flush, is the
 * stream's business, so the target is never charged as its own lock. A {@code StampedLock} or a
 * read-write lock's views cannot be confirmed and do not count.
 *
 * <p>Usage inside {@code @AsyncTest(includes = DetectorType.BLOCKING_IO_UNDER_LOCK)}:
 * <pre>{@code
 * synchronized (cache) {
 *     try (var held = AsyncTestContext.holdingLock(cache)) {   // not needed with the agent
 *         AsyncTestContext.blockingIoUnderLockDetector().recordBlockingIo(client, "HttpClient.send");
 *         response = client.send(request, handler);
 *     }
 * }
 * }</pre>
 *
 * @since 1.16.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER,
    note = "Per-lock state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector; the "
        + "call count is a LongAdder, threads a concurrent set filled through SelfGuard.addThreadId, "
        + "operations a ConcurrentHashMap key set, and the queued-waiter flag an AtomicBoolean.")
@AITestDriven(
    framework = {AITestDriven.Framework.JUNIT_5},
    coverageGoal = 80,
    testLocation = "src/test/java/se/deversity/asynctest/diagnostics/BlockingIoUnderLockDetectorTest.java"
)
public final class BlockingIoUnderLockDetector
        extends AbstractInstanceDetector<BlockingIoUnderLockDetector.LockState> {

    private static final String REMEDY = "Do the I/O outside the lock: read what the call needs under "
            + "the lock, release it, make the call, then take the lock again to publish the result "
            + "(re-checking what may have changed). For a cache, let one caller load while the others "
            + "wait on that entry's future, not on the whole cache's lock.";

    /** Operations kept per lock in the report, past which they are not listed. */
    static final int MAX_OPERATIONS = 16;

    /** What blocking I/O was made under one lock. */
    static final class LockState {
        final String label;
        final LongAdder calls = new LongAdder();
        final Set<Long> threadIds = ConcurrentHashMap.newKeySet();
        final Set<String> operations = ConcurrentHashMap.newKeySet();
        final AtomicBoolean waiterQueued = new AtomicBoolean();
        final AtomicReference<String> last = new AtomicReference<>();

        LockState(String label) {
            this.label = label;
        }
    }

    @Override
    LockState newState(Object instance, String label) {
        return new LockState(label);
    }

    @Override
    boolean keepsAfterCollection(LockState state) {
        return state.calls.sum() > 0;
    }

    /**
     * Records a blocking I/O call made by the calling thread, charged to the innermost lock on its
     * {@link HeldLocks} set that the lock itself confirms is held.
     *
     * @param target    the stream, channel, client or statement used; an in-memory one records
     *                  nothing, and it is never charged as its own lock; may be {@code null}
     * @param operation the call, for the report; {@code null} reads as "blocking I/O"
     */
    @SuppressWarnings("ReferenceEquality") // a stream's own lock is itself by identity
    public void recordBlockingIo(@Nullable Object target, @Nullable String operation) {
        if (inMemory(target)) {
            return;
        }
        for (int index = 0, depth = HeldLocks.depth(); index < depth; index++) {
            Object lock = HeldLocks.heldFromTop(index);
            if (lock != null && lock != target && heldByCurrentThread(lock)) { // NOPMD CompareObjectsWithEquals - a stream's own lock, by identity
                record(lock, operation);
                return;
            }
        }
    }

    /**
     * Records a blocking I/O call made by the calling thread while it holds {@code lock}, which is
     * confirmed against the lock itself.
     *
     * @param lock      the monitor, {@code ReentrantLock} or {@code ReentrantReadWriteLock} held;
     *                  {@code null}, or one the thread does not hold, records nothing
     * @param target    the stream, channel, client or statement used; may be {@code null}
     * @param operation the call, for the report; {@code null} reads as "blocking I/O"
     */
    @SuppressWarnings("ReferenceEquality") // a stream's own lock is itself by identity
    public void recordBlockingIo(@Nullable Object lock, @Nullable Object target, @Nullable String operation) {
        if (lock == null || lock == target || inMemory(target) || !heldByCurrentThread(lock)) { // NOPMD CompareObjectsWithEquals - a stream's own lock, by identity
            return;
        }
        record(lock, operation);
    }

    private void record(Object lock, @Nullable String operation) {
        Thread self = Thread.currentThread();
        String op = operation == null ? "blocking I/O" : operation;
        LockState s = stateFor(lock, null);
        s.calls.increment();
        SelfGuard.addThreadId(s.threadIds, self.threadId());
        if (s.operations.size() < MAX_OPERATIONS) {
            s.operations.add(op);
        }
        if (waitersQueued(lock)) {
            s.waiterQueued.set(true);
        }
        s.last.set(String.format("thread '%s' ran %s", self.getName(), op));
    }

    private static boolean inMemory(@Nullable Object target) {
        return target instanceof ByteArrayInputStream || target instanceof ByteArrayOutputStream
                || target instanceof StringReader || target instanceof StringWriter
                || target instanceof CharArrayReader || target instanceof CharArrayWriter;
    }

    /** {@return whether the calling thread holds {@code lock}, asked of the lock itself} */
    static boolean heldByCurrentThread(Object lock) {
        if (Thread.holdsLock(lock)) {
            return true;
        }
        if (lock instanceof ReentrantLock reentrant) {
            return reentrant.isHeldByCurrentThread();
        }
        return lock instanceof ReentrantReadWriteLock readWrite
                && (readWrite.isWriteLockedByCurrentThread() || readWrite.getReadHoldCount() > 0);
    }

    private static boolean waitersQueued(Object lock) {
        if (lock instanceof ReentrantLock reentrant) {
            return reentrant.hasQueuedThreads();
        }
        return lock instanceof ReentrantReadWriteLock readWrite && readWrite.hasQueuedThreads();
    }

    /**
     * Analyses what has been recorded and builds the report.
     *
     * @return the findings this detector collected during the run
     */
    public Report analyze() {
        Report r = new Report();
        for (LockState s : states()) {
            long calls = s.calls.sum();
            String last = s.last.get();
            if (calls == 0 || last == null) {
                continue;
            }
            int threads = s.threadIds.size();
            boolean queued = s.waiterQueued.get();
            boolean shared = threads >= 2 || queued;
            String operations = String.join(", ", new TreeSet<>(s.operations));
            String why = threads >= 2
                    ? threads + " threads made it, so each waited for the others' I/O"
                    : queued ? "a thread was queued on the lock while it ran"
                    : "one thread made it, so it is a convoy only if the lock is shared";
            String msg = String.format("%s under %s: %s (%d call(s): %s; last: %s).",
                    shared ? "Blocking I/O under a shared lock" : "Blocking I/O under a lock",
                    s.label, why, calls, operations, last);
            Map<String, Object> attributes = new LinkedHashMap<>();
            attributes.put("issue", shared ? "ioUnderSharedLock" : "ioUnderLock");
            attributes.put("lock", s.label);
            attributes.put("count", (int) Math.min(Integer.MAX_VALUE, calls));
            attributes.put("threads", threads);
            attributes.put("waiterQueued", queued);
            attributes.put("operations", operations);
            if (s.operations.size() == 1) {
                attributes.put("operation", operations);
            }
            attributes.put("last", last);
            r.violations.add(msg);
            r.structuredViolations.add(new Violation("BlockingIoUnderLock",
                    shared ? IssueSeverity.HIGH : IssueSeverity.MEDIUM, msg, List.of(),
                    Map.copyOf(attributes), Instant.now()));
        }
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    /** Clears every recorded lock. */
    public void reset() {
        clearStates();
    }

    /** What {@link #analyze()} found. */
    public static final class Report {
        /** Findings as human-readable lines, for the text report. */
        public final List<String> violations = new ArrayList<>();
        /** The same findings as {@link Violation} objects, for machine-readable reports. */
        public final List<Violation> structuredViolations = new ArrayList<>();

        /**
         * {@return whether there are issues}
         */
        public boolean hasIssues() {
            return !violations.isEmpty();
        }

        @Override
        public String toString() {
            if (violations.isEmpty()) {
                return "BLOCKING I/O UNDER LOCK - clean";
            }
            StringBuilder sb = new StringBuilder("BLOCKING I/O UNDER LOCK DETECTED:\n");
            for (String v : violations) {
                sb.append("  - ").append(v).append('\n');
            }
            sb.append("  Fix: ").append(REMEDY).append('\n');
            return sb.toString();
        }
    }
}
