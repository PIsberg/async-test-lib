package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Detects a mapped buffer, or a slice or duplicate of one, used after its mapping was unmapped, and
 * a file truncated below a mapping that is still live (#2174).
 *
 * <p>A {@code MappedByteBuffer} has no {@code close()}, so storage engines unmap with
 * {@code Unsafe.invokeCleaner}, which Windows needs before a mapped file can be deleted or renamed.
 * A slice or duplicate shares the root's address: used after the unmap, it crashes the JVM with
 * {@code SIGSEGV} or reads whatever was mapped there next. Truncating the file below a live mapping
 * turns any later access past the new end into {@code SIGBUS} on Linux (Windows refuses the
 * truncate instead). Neither is a Java exception a test can catch, so a detector has to see the
 * sequence before the access runs.
 *
 * <p>Call {@link #recordMapped(Path, ByteBuffer, long)} after {@code FileChannel.map},
 * {@link #recordView(ByteBuffer, ByteBuffer, long)} for each {@code slice} or {@code duplicate},
 * {@link #recordAccess(ByteBuffer)} before using a buffer, {@link #recordUnmap(ByteBuffer)} before
 * the cleaner runs, and {@link #recordTruncate(Path, long)} before {@code FileChannel.truncate}.
 * Each is judged when it arrives:
 * <ul>
 *   <li>{@code useAfterUnmap} ({@code CRITICAL}): a buffer of an unmapped mapping is used;</li>
 *   <li>{@code accessPastTruncation} ({@code CRITICAL}): a buffer whose region runs past the size
 *       its live mapping's file was truncated to is used;</li>
 *   <li>{@code truncatedUnderMapping} ({@code HIGH}): a file is truncated below the end of a mapping
 *       of it that has not been unmapped.</li>
 * </ul>
 *
 * <p>Concurrent reads of a live mapping, disjoint slices included, are silent, and so is an unmap
 * after the last use, ordered by a join, a latch or a lock. A use recorded before an unmap that
 * then runs while the use is in progress is not reported. A mapping the garbage collector has
 * dropped is unmapped and no longer live. Files are reported by name only.
 *
 * <p>Usage inside {@code @AsyncTest(includes = DetectorType.MAPPED_BYTE_BUFFER_LIFECYCLE_RACE)}:
 * <pre>{@code
 * var d = AsyncTestContext.mappedByteBufferLifecycleRaceDetector();
 * MappedByteBuffer m = channel.map(READ_ONLY, 0, size);
 * d.recordMapped(path, m, 0);
 * d.recordAccess(m);
 * m.get(0);
 * }</pre>
 *
 * @since 1.16.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER,
    note = "Per-buffer state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector; a "
        + "view points at its root's state, and a root's unmap and truncation are changed and read "
        + "under that root's own lock object. Findings are tallies in a ConcurrentHashMap, each under "
        + "its own monitor.")
@AITestDriven(
    framework = {AITestDriven.Framework.JUNIT_5},
    coverageGoal = 80,
    testLocation = "src/test/java/se/deversity/asynctest/diagnostics/MappedByteBufferLifecycleRaceDetectorTest.java"
)
public final class MappedByteBufferLifecycleRaceDetector
        extends AbstractInstanceDetector<MappedByteBufferLifecycleRaceDetector.BufferState> {

    private static final String REMEDY = "Unmap only after every reader of the mapping and of all its "
            + "slices and duplicates has finished (join them, or take a write lock the readers share), "
            + "and drop every reference to them first. Unmap before truncating the file below a "
            + "mapping, or keep the file at least as long as the mapping.";

    private static final String AFTER_UNMAP = "useAfterUnmap";
    private static final String PAST_TRUNCATION = "accessPastTruncation";
    private static final String TRUNCATED = "truncatedUnderMapping";

    /** A mapping's root: its file, and whether it was unmapped or truncated, guarded by its own lock object. */
    static final class Root {
        final String label;
        final String file;
        final String fileName;
        final long position;
        final long end;
        final WeakReference<ByteBuffer> buffer;
        /** Guards the fields below; never handed out. */
        private final Object guard = new Object();
        @Nullable String unmappedBy;
        long truncatedTo = Long.MAX_VALUE;
        @Nullable String truncatedBy;

        Root(String label, String file, String fileName, long position, long size, ByteBuffer buffer) {
            this.label = label;
            this.file = file;
            this.fileName = fileName;
            this.position = position;
            this.end = position + size;
            this.buffer = new WeakReference<>(buffer);
        }
    }

    /** What is known of one buffer: its root and the file region it covers. */
    static final class BufferState {
        final String label;
        volatile @Nullable Root root;
        volatile long start;
        volatile long end;

        BufferState(String label) {
            this.label = label;
        }
    }

    /** Findings of one kind for one mapping; guarded by its own monitor. */
    static final class Tally {
        final String issue;
        final String mapping;
        final String fileName;
        long count;
        @Nullable String last;

        Tally(String issue, String mapping, String fileName) {
            this.issue = issue;
            this.mapping = mapping;
            this.fileName = fileName;
        }
    }

    private final Map<String, Tally> tallies = new ConcurrentHashMap<>();

    @Override
    BufferState newState(Object instance, String label) {
        return new BufferState(label);
    }

    /**
     * Records that {@code mapping} maps {@code file} from {@code position}, for its capacity.
     *
     * @param file     the mapped file; {@code null} records nothing
     * @param mapping  the buffer {@code FileChannel.map} returned; {@code null} records nothing
     * @param position the file offset it starts at
     */
    public void recordMapped(@Nullable Path file, @Nullable ByteBuffer mapping, long position) {
        if (file == null || mapping == null) {
            return;
        }
        BufferState s = stateFor(mapping, null, "mapping");
        Path name = file.getFileName();
        String key = file.toAbsolutePath().normalize().toString();
        s.root = new Root(s.label, key, name == null ? key : name.toString(), position, mapping.capacity(), mapping);
        s.start = position;
        s.end = position + mapping.capacity();
    }

    /**
     * Records that {@code view} is a slice or duplicate of {@code parent}, starting {@code offset}
     * bytes into it. A parent the detector does not know records nothing.
     *
     * @param parent the buffer it was made from
     * @param view   the slice or duplicate
     * @param offset where in {@code parent} it starts; {@code 0} for a duplicate
     */
    public void recordView(@Nullable ByteBuffer parent, @Nullable ByteBuffer view, long offset) {
        if (parent == null || view == null) {
            return;
        }
        BufferState p = trackedState(parent);
        if (p == null || p.root == null) {
            return;
        }
        BufferState v = stateFor(view, null, "view");
        v.start = p.start + offset;
        v.end = v.start + view.capacity();
        v.root = p.root;
    }

    /**
     * Records that the calling thread is about to read or write {@code buffer}.
     *
     * @param buffer the buffer; one the detector does not know records nothing
     */
    public void recordAccess(@Nullable ByteBuffer buffer) {
        if (buffer == null) {
            return;
        }
        BufferState s = trackedState(buffer);
        if (s == null) {
            return;
        }
        Root root = s.root;
        if (root == null) {
            return;
        }
        String thread = Thread.currentThread().getName();
        String unmappedBy;
        long truncatedTo;
        String truncatedBy;
        synchronized (root.guard) {
            unmappedBy = root.unmappedBy;
            truncatedTo = root.truncatedTo;
            truncatedBy = root.truncatedBy;
        }
        if (unmappedBy != null) {
            tally(AFTER_UNMAP, root, String.format("thread '%s' used it after thread '%s' unmapped it", thread, unmappedBy));
        } else if (s.end > truncatedTo) {
            tally(PAST_TRUNCATION, root, String.format(
                    "thread '%s' used bytes [%d, %d) after thread '%s' truncated the file to %d",
                    thread, s.start, s.end, truncatedBy, truncatedTo));
        }
    }

    /**
     * Records that the mapping {@code buffer} belongs to is about to be unmapped.
     *
     * @param buffer the root mapping, or a view of it; one the detector does not know records nothing
     */
    public void recordUnmap(@Nullable ByteBuffer buffer) {
        if (buffer == null) {
            return;
        }
        BufferState s = trackedState(buffer);
        Root root = s == null ? null : s.root;
        if (root == null) {
            return;
        }
        synchronized (root.guard) {
            if (root.unmappedBy == null) {
                root.unmappedBy = Thread.currentThread().getName();
            }
        }
    }

    /**
     * Records that {@code file} is about to be truncated to {@code newSize} bytes.
     *
     * @param file    the file; {@code null} records nothing
     * @param newSize the size it is truncated to
     */
    public void recordTruncate(@Nullable Path file, long newSize) {
        if (file == null) {
            return;
        }
        String key = file.toAbsolutePath().normalize().toString();
        String thread = Thread.currentThread().getName();
        List<Root> seen = new ArrayList<>();
        for (BufferState s : states()) {
            Root root = s.root;
            if (root == null || !root.file.equals(key) || seen.contains(root) || root.buffer.get() == null) {
                continue;
            }
            seen.add(root);
            boolean live;
            synchronized (root.guard) {
                live = root.unmappedBy == null;
                if (live && newSize < root.end) {
                    root.truncatedTo = Math.min(root.truncatedTo, newSize);
                    root.truncatedBy = thread;
                }
            }
            if (live && newSize < root.end) {
                tally(TRUNCATED, root, String.format(
                        "thread '%s' truncated the file to %d under a live mapping of [%d, %d)",
                        thread, newSize, root.position, root.end));
            }
        }
    }

    private void tally(String issue, Root root, String last) {
        Tally t = tallies.computeIfAbsent(issue + '|' + root.label, k -> new Tally(issue, root.label, root.fileName));
        synchronized (t) {
            t.count++;
            t.last = last;
        }
    }

    /**
     * Analyses what has been recorded and builds the report.
     *
     * @return the findings this detector collected during the run
     */
    public Report analyze() {
        Report r = new Report();
        for (Tally src : tallies.values()) {
            long count;
            String last;
            synchronized (src) {
                count = src.count;
                last = src.last;
            }
            if (count == 0 || last == null) {
                continue;
            }
            String head;
            IssueSeverity severity = IssueSeverity.CRITICAL;
            switch (src.issue) {
                case AFTER_UNMAP -> head = String.format("Mapped buffer used after unmap on %s (%s): the "
                        + "address may already hold another mapping, so the access crashes the JVM or "
                        + "reads foreign memory", src.mapping, src.fileName);
                case PAST_TRUNCATION -> head = String.format("Mapped buffer used past truncation on %s (%s): "
                        + "the bytes are no longer backed by the file, so the access faults with SIGBUS",
                        src.mapping, src.fileName);
                default -> {
                    head = String.format("File truncated under a live mapping %s (%s): any later access past "
                            + "the new end faults", src.mapping, src.fileName);
                    severity = IssueSeverity.HIGH;
                }
            }
            String msg = head + String.format(" (%d time(s), last: %s).", count, last);
            Map<String, Object> attributes = new LinkedHashMap<>();
            attributes.put("issue", src.issue);
            attributes.put("mapping", src.mapping);
            attributes.put("file", src.fileName);
            attributes.put("count", (int) Math.min(Integer.MAX_VALUE, count));
            attributes.put("last", last);
            r.violations.add(msg);
            r.structuredViolations.add(new Violation("MappedByteBufferLifecycleRace", severity, msg, List.of(),
                    Map.copyOf(attributes), Instant.now()));
        }
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    /** Clears every tracked buffer and finding. */
    public void reset() {
        clearStates();
        tallies.clear();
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
                return "MAPPED BYTE BUFFER LIFECYCLE RACE - clean";
            }
            StringBuilder sb = new StringBuilder("MAPPED BYTE BUFFER LIFECYCLE RACE DETECTED:\n");
            for (String v : violations) {
                sb.append("  - ").append(v).append('\n');
            }
            sb.append("  Fix: ").append(REMEDY).append('\n');
            return sb.toString();
        }
    }
}
