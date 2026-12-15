package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousChannelGroup;
import java.nio.channels.AsynchronousFileChannel;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Detects overlapping reads or writes on an asynchronous socket channel, buffers touched while an
 * asynchronous operation still owns them, and channel groups left running (#2173).
 *
 * <p>An {@code AsynchronousSocketChannel} allows one pending read and one pending write at a time.
 * A second write while one is pending, from a heartbeat timer or a retry path, throws
 * {@code WritePendingException}; code that passes in tests because the writes never overlapped fails
 * under load, and code that catches the exception and retries hides it. Between {@code read(buf)} or
 * {@code write(buf)} and its completion the proactor owns {@code buf}: a {@code clear()}, a
 * {@code put} or a second I/O call on it in that window, even on the submitting thread, corrupts the
 * bytes on the wire or in the buffer, and no exception says so. A custom
 * {@code AsynchronousChannelGroup} that is never shut down keeps its pool threads.
 *
 * <p>Call {@link #recordRead(Object, ByteBuffer)} or {@link #recordWrite(Object, ByteBuffer)} before
 * submitting, {@link #recordCompleted(Object, ByteBuffer)} when the operation completes or fails (in
 * the {@code CompletionHandler}, or after {@code Future.get()}), {@link #recordBufferAccess(ByteBuffer)}
 * before using a buffer, and {@link #recordGroupCreated(AsynchronousChannelGroup)} after creating a
 * group. Findings:
 * <ul>
 *   <li>{@code pendingOverlap} ({@code HIGH}): a read, or a write, submitted on a channel while one
 *       is still pending on it. Not for an {@code AsynchronousFileChannel}, which allows any number
 *       of concurrent operations. The refused operation is not counted as pending;</li>
 *   <li>{@code bufferInFlight} ({@code CRITICAL}): a buffer used, or submitted again, while an
 *       operation it was submitted to has not completed;</li>
 *   <li>{@code unshutdownGroup} ({@code MEDIUM}): a group created in a round is not shut down when
 *       the round is judged.</li>
 * </ul>
 *
 * <p>The first two are decided when the second call arrives, against what is pending then, so they
 * report the overlap that happened, not one that could have; completion-chained writes and buffer
 * reuse after completion are silent. Channels and buffers are matched by identity and reported by
 * label only. At most {@value #MAX_PENDING} operations are tracked as pending at once.
 *
 * <p>Usage inside {@code @AsyncTest(includes = DetectorType.NIO_ASYNC_CHANNEL_CONCURRENCY)}:
 * <pre>{@code
 * var d = AsyncTestContext.nioAsyncChannelConcurrencyDetector();
 * d.recordWrite(channel, buf);
 * channel.write(buf, buf, handler);
 * // in handler.completed(n, buf): d.recordCompleted(channel, buf);
 * }</pre>
 *
 * @since 1.16.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.SYNCHRONIZED,
    note = "Pending operations and the round's groups are lists guarded by one monitor, so a "
        + "submission is judged against exactly the operations pending when it arrives; findings "
        + "are tallies in a ConcurrentHashMap, each under its own monitor.")
@AITestDriven(
    framework = {AITestDriven.Framework.JUNIT_5},
    coverageGoal = 80,
    testLocation = "src/test/java/se/deversity/asynctest/diagnostics/NioAsyncChannelConcurrencyDetectorTest.java"
)
public final class NioAsyncChannelConcurrencyDetector implements RoundScoped {

    /** Operations tracked as pending at once; past it new ones are counted and dropped. */
    static final int MAX_PENDING = 4096;

    private static final String REMEDY = "Keep one outbound queue per channel and start the next write "
            + "from the previous write's completion; never touch a buffer between submitting it and its "
            + "completion, and give each in-flight operation its own buffer. Shut down every "
            + "AsynchronousChannelGroup you create.";

    private static final String OVERLAP = "pendingOverlap";
    private static final String IN_FLIGHT = "bufferInFlight";
    private static final String UNSHUTDOWN = "unshutdownGroup";

    /** One submitted operation still owning its buffer. */
    private record Pending(Object channel, boolean write, ByteBuffer buffer, String thread) {
    }

    /** Findings of one kind for one channel; guarded by its own monitor. */
    static final class Tally {
        final String issue;
        final String channel;
        final String operation;
        long count;
        @Nullable String last;

        Tally(String issue, String channel, String operation) {
            this.issue = issue;
            this.channel = channel;
            this.operation = operation;
        }
    }

    private final Object lock = new Object();
    private final List<Pending> pending = new ArrayList<>();
    private final List<AsynchronousChannelGroup> roundGroups = new ArrayList<>();
    private final LongAdder dropped = new LongAdder();
    private final Map<String, Tally> tallies = new ConcurrentHashMap<>();
    private final UnnamedLabels labels = new UnnamedLabels();

    /**
     * Records that the calling thread is about to submit a read into {@code buffer}.
     *
     * @param channel the channel; {@code null} records nothing
     * @param buffer  the buffer; {@code null} records nothing
     */
    public void recordRead(@Nullable Object channel, @Nullable ByteBuffer buffer) {
        submit(channel, false, buffer);
    }

    /**
     * Records that the calling thread is about to submit a write from {@code buffer}.
     *
     * @param channel the channel; {@code null} records nothing
     * @param buffer  the buffer; {@code null} records nothing
     */
    public void recordWrite(@Nullable Object channel, @Nullable ByteBuffer buffer) {
        submit(channel, true, buffer);
    }

    @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // channels and buffers are themselves by identity
    private void submit(@Nullable Object channel, boolean write, @Nullable ByteBuffer buffer) {
        if (channel == null || buffer == null) {
            return;
        }
        String thread = Thread.currentThread().getName();
        String op = write ? "write" : "read";
        synchronized (lock) {
            boolean oneDirection = !(channel instanceof AsynchronousFileChannel);
            for (Pending p : pending) {
                if (oneDirection && p.channel == channel && p.write == write) {
                    tally(OVERLAP, channel, op, String.format(
                            "thread '%s' submitted a %s while thread '%s' still had one pending", thread, op, p.thread));
                    return;                               // the JDK refuses it, so it owns nothing
                }
            }
            for (Pending p : pending) {
                if (p.buffer == buffer) {
                    tally(IN_FLIGHT, p.channel, p.write ? "write" : "read", String.format(
                            "thread '%s' submitted a %s with a buffer thread '%s' had handed to a pending %s",
                            thread, op, p.thread, p.write ? "write" : "read"));
                    break;
                }
            }
            if (pending.size() >= MAX_PENDING) {
                dropped.increment();
                return;
            }
            pending.add(new Pending(channel, write, buffer, thread));
        }
    }

    /**
     * Records that the operation that took {@code buffer} on {@code channel} completed or failed.
     *
     * @param channel the channel; {@code null} records nothing
     * @param buffer  the buffer the operation was submitted with; {@code null} records nothing
     */
    @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // matched by identity
    public void recordCompleted(@Nullable Object channel, @Nullable ByteBuffer buffer) {
        if (channel == null || buffer == null) {
            return;
        }
        synchronized (lock) {
            for (Iterator<Pending> it = pending.iterator(); it.hasNext(); ) {
                Pending p = it.next();
                if (p.channel == channel && p.buffer == buffer) {
                    it.remove();
                    return;
                }
            }
        }
    }

    /**
     * Records that the calling thread is about to read or change {@code buffer}.
     *
     * @param buffer the buffer; {@code null} records nothing
     */
    @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // matched by identity
    public void recordBufferAccess(@Nullable ByteBuffer buffer) {
        if (buffer == null) {
            return;
        }
        String thread = Thread.currentThread().getName();
        synchronized (lock) {
            for (Pending p : pending) {
                if (p.buffer == buffer) {
                    String op = p.write ? "write" : "read";
                    tally(IN_FLIGHT, p.channel, op, String.format(
                            "thread '%s' used a buffer thread '%s' had handed to a pending %s", thread, p.thread, op));
                    return;
                }
            }
        }
    }

    /**
     * Records that {@code group} was created in this round.
     *
     * @param group the group; {@code null} records nothing
     */
    public void recordGroupCreated(@Nullable AsynchronousChannelGroup group) {
        if (group == null) {
            return;
        }
        synchronized (lock) {
            roundGroups.add(group);
        }
    }

    /** Judges the groups of the round that just ended and starts a new one. */
    @Override
    public void markInvocationStart() {
        List<AsynchronousChannelGroup> ended;
        synchronized (lock) {
            ended = new ArrayList<>(roundGroups);
            roundGroups.clear();
        }
        judgeGroups(ended, tallies);
    }

    private void judgeGroups(List<AsynchronousChannelGroup> groups, Map<String, Tally> into) {
        for (AsynchronousChannelGroup g : groups) {
            if (!g.isShutdown()) {
                tally(into, UNSHUTDOWN, labels.of(g, "group"), "-",
                        "created in the round and still running when it ended");
            }
        }
    }

    private void tally(String issue, Object channel, String op, String last) {
        tally(tallies, issue, labels.of(channel, "channel"), op, last);
    }

    private static void tally(Map<String, Tally> into, String issue, String label, String op, String last) {
        Tally t = into.computeIfAbsent(issue + '|' + label + '|' + op, k -> new Tally(issue, label, op));
        synchronized (t) {
            t.count++;
            t.last = last;
        }
    }

    /** {@return operations not tracked because {@value #MAX_PENDING} were already pending} */
    public long droppedOperations() {
        return dropped.sum();
    }

    /**
     * Analyses what has been recorded, the current round's groups included, and builds the report.
     *
     * @return the findings this detector collected during the run
     */
    public Report analyze() {
        Map<String, Tally> all = new LinkedHashMap<>();
        for (Map.Entry<String, Tally> e : tallies.entrySet()) {
            Tally src = e.getValue();
            Tally copy = new Tally(src.issue, src.channel, src.operation);
            synchronized (src) {
                copy.count = src.count;
                copy.last = src.last;
            }
            all.put(e.getKey(), copy);
        }
        List<AsynchronousChannelGroup> current;
        synchronized (lock) {
            current = new ArrayList<>(roundGroups);
        }
        judgeGroups(current, all);
        Report r = new Report();
        for (Tally t : all.values()) {
            if (t.count == 0 || t.last == null) {
                continue;
            }
            String head;
            IssueSeverity severity;
            switch (t.issue) {
                case OVERLAP -> {
                    head = String.format("Overlapping %s on %s: one %s may be pending per channel, so the "
                            + "second throws %sPendingException whenever they meet", t.operation, t.channel,
                            t.operation, "write".equals(t.operation) ? "Write" : "Read");
                    severity = IssueSeverity.HIGH;
                }
                case IN_FLIGHT -> {
                    head = String.format("Buffer in flight on %s: a buffer was used while its pending %s "
                            + "still owned it, which corrupts the bytes without any exception", t.channel, t.operation);
                    severity = IssueSeverity.CRITICAL;
                }
                default -> {
                    head = String.format("Channel group %s was never shut down: its pool threads stay alive",
                            t.channel);
                    severity = IssueSeverity.MEDIUM;
                }
            }
            String msg = head + String.format(" (%d time(s), last: %s).", t.count, t.last);
            Map<String, Object> attributes = new LinkedHashMap<>();
            attributes.put("issue", t.issue);
            attributes.put(UNSHUTDOWN.equals(t.issue) ? "group" : "channel", t.channel);
            attributes.put("operation", t.operation);
            attributes.put("count", (int) Math.min(Integer.MAX_VALUE, t.count));
            attributes.put("last", t.last);
            r.violations.add(msg);
            r.structuredViolations.add(new Violation("NioAsyncChannelConcurrency", severity, msg, List.of(),
                    Map.copyOf(attributes), Instant.now()));
        }
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    /** Clears every pending operation, group and finding. */
    public void reset() {
        synchronized (lock) {
            pending.clear();
            roundGroups.clear();
        }
        tallies.clear();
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
                return "NIO ASYNC CHANNEL CONCURRENCY - clean";
            }
            StringBuilder sb = new StringBuilder("NIO ASYNC CHANNEL CONCURRENCY DETECTED:\n");
            for (String v : violations) {
                sb.append("  - ").append(v).append('\n');
            }
            sb.append("  Fix: ").append(REMEDY).append('\n');
            return sb.toString();
        }
    }
}
