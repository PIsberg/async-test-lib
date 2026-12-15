package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.nio.channels.FileLock;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * Detects {@code FileLock}s taken by two threads of one JVM on overlapping ranges of one file with
 * nothing in the JVM serializing them, and file locks left valid at the end of a round (#2167).
 *
 * <p>A {@code FileLock} is held on behalf of the whole JVM, not a thread and not a channel. Two
 * threads that lock overlapping ranges of the same file, even through two channels opened
 * separately, do not wait for each other: the second gets {@code OverlappingFileLockException}
 * whenever the holds meet in time. In a test whose holds happen not to meet, the bug is latent and
 * surfaces under load. {@code FileChannel}'s own javadoc says file locks are not for coordinating
 * threads; embedded stores (Lucene, H2, Chronicle) pair them with an in-JVM lock table for this
 * reason.
 *
 * <p>Call {@link #recordLockAttempt(Path, long, long)} before {@code lock()} or {@code tryLock()},
 * and {@link #recordLockAcquired(Path, FileLock)} with the lock it returned; the second alone also
 * counts as the attempt. At each attempt the detector notes the JVM locks the calling thread holds,
 * walking its {@link HeldLocks} set and confirming each against the lock itself, as
 * {@link BlockingIoUnderLockDetector} does. Each round is judged when the next starts, and the last
 * at {@link #analyze()}:
 * <ul>
 *   <li>{@code unserializedFileLock} ({@code HIGH}): two threads attempted overlapping ranges of one
 *       file and held no JVM lock in common. Reported whether or not the holds met, which is what
 *       makes it deterministic;</li>
 *   <li>{@code leakedFileLock} ({@code MEDIUM}): a lock recorded in the round is still valid when
 *       the round is judged.</li>
 * </ul>
 *
 * <p>It errs toward silence: disjoint ranges, one thread locking twice, and spans serialized by a
 * shared {@code synchronized} block or {@code ReentrantLock} are not reported. A JVM lock counts only
 * when it is on the thread's {@code HeldLocks} set (declared with
 * {@code AsyncTestContext.holdingLock}, or woven by the agent) and confirmed held. Files are told
 * apart by their absolute normalized path, and reported by file name only. At most
 * {@value #MAX_ATTEMPTS_PER_ROUND} attempts are kept per round.
 *
 * <p>Usage inside {@code @AsyncTest(includes = DetectorType.NIO_FILE_LOCK_CONCURRENCY)}:
 * <pre>{@code
 * var d = AsyncTestContext.nioFileLockConcurrencyDetector();
 * d.recordLockAttempt(path, 0, Long.MAX_VALUE);
 * FileLock lock = channel.lock();
 * d.recordLockAcquired(path, lock);
 * }</pre>
 *
 * @since 1.16.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER,
    note = "Attempts of the current round go on a ConcurrentLinkedQueue bounded by an AtomicInteger; "
        + "each attempt's FileLock link is volatile. A round is judged on the runner thread in "
        + "markInvocationStart, after its workers finished, or on a copy in analyze(); judged "
        + "findings are tallies in a ConcurrentHashMap, each under its own monitor.")
@AITestDriven(
    framework = {AITestDriven.Framework.JUNIT_5},
    coverageGoal = 80,
    testLocation = "src/test/java/se/deversity/asynctest/diagnostics/NioFileLockConcurrencyDetectorTest.java"
)
public final class NioFileLockConcurrencyDetector implements RoundScoped {

    /** Attempts kept per round; past it they are counted and dropped. */
    static final int MAX_ATTEMPTS_PER_ROUND = 4096;

    private static final String REMEDY = "Serialize file locking inside the JVM: guard the span from "
            + "lock() to release() with one shared ReentrantLock or monitor per file (an in-JVM lock "
            + "table, as Lucene and H2 keep), and use the FileLock only against other processes. "
            + "Release every FileLock in a finally, or with try-with-resources.";

    private static final String UNSERIALIZED = "unserializedFileLock";
    private static final String LEAKED = "leakedFileLock";

    /** One lock attempt: who, which file and range, and the JVM locks held at the time. */
    static final class Attempt {
        final long threadId;
        final String thread;
        final String file;
        final String fileName;
        final long position;
        final long end;
        final List<Object> jvmLocks;
        volatile @Nullable FileLock lock;

        Attempt(Thread t, String file, String fileName, long position, long end, List<Object> jvmLocks) {
            this.threadId = t.threadId();
            this.thread = t.getName();
            this.file = file;
            this.fileName = fileName;
            this.position = position;
            this.end = end;
            this.jvmLocks = jvmLocks;
        }

        boolean overlaps(Attempt other) {
            return position < other.end && other.position < end;
        }

        @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // a lock is itself by identity
        boolean sharesAJvmLockWith(Attempt other) {
            for (Object mine : jvmLocks) {
                for (Object theirs : other.jvmLocks) {
                    if (mine == theirs) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    /** Findings of one kind for one file; guarded by its own monitor. */
    static final class Tally {
        final String issue;
        final String fileName;
        long count;
        @Nullable String last;

        Tally(String issue, String fileName) {
            this.issue = issue;
            this.fileName = fileName;
        }
    }

    private final Queue<Attempt> round = new ConcurrentLinkedQueue<>();
    private final AtomicInteger roundSize = new AtomicInteger();
    private final LongAdder dropped = new LongAdder();
    private final Map<String, Tally> judged = new ConcurrentHashMap<>();

    /**
     * Records that the calling thread is about to lock {@code [position, position + size)} of
     * {@code file}.
     *
     * @param file     the file; {@code null} records nothing
     * @param position the start of the range; negative records nothing
     * @param size     the length of the range, {@code Long.MAX_VALUE} for {@code lock()}; negative
     *                 records nothing
     */
    public void recordLockAttempt(@Nullable Path file, long position, long size) {
        if (file == null || position < 0 || size < 0) {
            return;
        }
        add(file, position, size);
    }

    /**
     * Records the lock {@code lock()} or {@code tryLock()} returned for {@code file}. It is matched to
     * this thread's attempt on the same range, or counts as the attempt when there was none.
     *
     * @param file the file; {@code null} records nothing
     * @param lock the lock; {@code null} (a {@code tryLock} that lost to another process) records nothing
     */
    public void recordLockAcquired(@Nullable Path file, @Nullable FileLock lock) {
        if (file == null || lock == null) {
            return;
        }
        String key = key(file);
        long self = Thread.currentThread().threadId();
        long end = end(lock.position(), lock.size());
        Attempt match = null;
        for (Attempt a : round) {
            if (a.threadId == self && a.lock == null && a.position == lock.position() && a.end == end
                    && a.file.equals(key)) {
                match = a;
            }
        }
        if (match == null) {
            match = add(file, lock.position(), lock.size());
        }
        if (match != null) {
            match.lock = lock;
        }
    }

    private @Nullable Attempt add(Path file, long position, long size) {
        if (roundSize.incrementAndGet() > MAX_ATTEMPTS_PER_ROUND) {
            roundSize.decrementAndGet();
            dropped.increment();
            return null;
        }
        Path name = file.getFileName();
        Attempt a = new Attempt(Thread.currentThread(), key(file), name == null ? key(file) : name.toString(),
                position, end(position, size), jvmLocksHeld());
        round.add(a);
        return a;
    }

    /** {@return the JVM locks on the calling thread's HeldLocks set that it really holds, innermost first} */
    static List<Object> jvmLocksHeld() {
        List<Object> held = new ArrayList<>();
        for (int index = 0, depth = HeldLocks.depth(); index < depth; index++) {
            Object lock = HeldLocks.heldFromTop(index);
            if (lock != null && BlockingIoUnderLockDetector.heldByCurrentThread(lock)) {
                held.add(lock);
            }
        }
        return held;
    }

    private static String key(Path file) {
        return file.toAbsolutePath().normalize().toString();
    }

    private static long end(long position, long size) {
        return size > Long.MAX_VALUE - position ? Long.MAX_VALUE : position + size;
    }

    /** Judges the round that just ended and starts a new one. */
    @Override
    public void markInvocationStart() {
        List<Attempt> ended = new ArrayList<>(round);
        round.clear();
        roundSize.set(0);
        judge(ended, judged);
    }

    /** Adds the findings of one round's attempts to {@code into}. */
    private static void judge(List<Attempt> attempts, Map<String, Tally> into) {
        Map<String, List<Attempt>> byFile = new LinkedHashMap<>();
        for (Attempt a : attempts) {
            byFile.computeIfAbsent(a.file, k -> new ArrayList<>()).add(a);
        }
        for (List<Attempt> onFile : byFile.values()) {
            for (int i = 0; i < onFile.size(); i++) {
                Attempt a = onFile.get(i);
                for (int j = i + 1; j < onFile.size(); j++) {
                    Attempt b = onFile.get(j);
                    if (a.threadId != b.threadId && a.overlaps(b) && !a.sharesAJvmLockWith(b)) {
                        tally(into, UNSERIALIZED, a, String.format(
                                "threads '%s' and '%s' locked overlapping ranges of %s holding no JVM lock in common",
                                a.thread, b.thread, a.fileName));
                    }
                }
                FileLock lock = a.lock;
                if (lock != null && lock.isValid()) {
                    tally(into, LEAKED, a, String.format(
                            "thread '%s' left its lock on %s valid at the end of the round", a.thread, a.fileName));
                }
            }
        }
    }

    private static void tally(Map<String, Tally> into, String issue, Attempt a, String last) {
        Tally t = into.computeIfAbsent(issue + '|' + a.file, k -> new Tally(issue, a.fileName));
        synchronized (t) {
            t.count++;
            t.last = last;
        }
    }

    /** {@return attempts dropped because a round passed {@value #MAX_ATTEMPTS_PER_ROUND}} */
    public long droppedAttempts() {
        return dropped.sum();
    }

    /**
     * Analyses what has been recorded, the current round included, and builds the report.
     *
     * @return the findings this detector collected during the run
     */
    public Report analyze() {
        Map<String, Tally> all = new LinkedHashMap<>();
        for (Map.Entry<String, Tally> e : judged.entrySet()) {
            Tally src = e.getValue();
            Tally copy = new Tally(src.issue, src.fileName);
            synchronized (src) {
                copy.count = src.count;
                copy.last = src.last;
            }
            all.put(e.getKey(), copy);
        }
        judge(new ArrayList<>(round), all);
        Report r = new Report();
        for (Tally t : all.values()) {
            if (t.count == 0 || t.last == null) {
                continue;
            }
            boolean leaked = LEAKED.equals(t.issue);
            String msg = String.format("%s on %s: %s (%d time(s), last: %s).",
                    leaked ? "Leaked file lock" : "Unserialized file locking", t.fileName,
                    leaked ? "a FileLock outlived the round that took it, so the next holder in "
                            + "this JVM gets OverlappingFileLockException"
                            : "a FileLock belongs to the whole JVM, so overlapping holds by two threads "
                            + "throw OverlappingFileLockException whenever they meet",
                    t.count, t.last);
            Map<String, Object> attributes = new LinkedHashMap<>();
            attributes.put("issue", t.issue);
            attributes.put("file", t.fileName);
            attributes.put("count", (int) Math.min(Integer.MAX_VALUE, t.count));
            attributes.put("last", t.last);
            r.violations.add(msg);
            r.structuredViolations.add(new Violation("NioFileLockConcurrency",
                    leaked ? IssueSeverity.MEDIUM : IssueSeverity.HIGH, msg, List.of(),
                    Map.copyOf(attributes), Instant.now()));
        }
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    /** Clears every attempt and finding. */
    public void reset() {
        round.clear();
        roundSize.set(0);
        judged.clear();
        dropped.reset();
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
                return "NIO FILE LOCK CONCURRENCY - clean";
            }
            StringBuilder sb = new StringBuilder("NIO FILE LOCK CONCURRENCY DETECTED:\n");
            for (String v : violations) {
                sb.append("  - ").append(v).append('\n');
            }
            sb.append("  Fix: ").append(REMEDY).append('\n');
            return sb.toString();
        }
    }
}
