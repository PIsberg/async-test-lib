package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Detects a resource whose {@code close()} races its own operations or a second {@code close()}
 * on another thread (#2162).
 *
 * <p>A shared {@code AutoCloseable} that frees a native handle, a buffer or a connection on close
 * has three ways to go wrong under concurrency, and none of them fails reliably: two threads run
 * the teardown at once and free the handle twice (LmdbJava's {@code Env.close()}, async-findings
 * #1991); an operation is still in flight on one thread while another closes the resource under it
 * (Apache CXF's {@code contentLength()} racing {@code close()}, #1995); or an operation starts after
 * another thread's close returned and runs against a torn-down resource (Axon delivering to a
 * closed stream, #1893). The JDK guards its own channels; a library wrapping a native or pooled
 * resource usually guards with a plain {@code boolean closed}, which two threads both read as
 * {@code false}.
 *
 * <p>The test body, or the resource itself, records where an operation and the teardown begin and
 * end. Record an operation once it has passed the resource's own open check, and the close once
 * the caller has won whatever gate makes close idempotent, around the part that actually tears
 * down: an {@code AtomicBoolean.compareAndSet(false, true)} loser, or a {@code close()} that
 * returns because the resource is already closed, records nothing, which is what keeps a correct
 * resource silent. Each record takes a number from one sequence, and the records of one round are
 * replayed in that order when the round ends, so the verdict never depends on a clock. Four
 * findings, all {@code HIGH}:
 * <ul>
 *   <li>{@code concurrentClose}: a thread starts the teardown while another thread is inside it;</li>
 *   <li>{@code doubleClose}: a thread runs the teardown after another thread's teardown finished,
 *       so the resource was torn down twice;</li>
 *   <li>{@code useDuringClose}: an operation and a teardown on two threads overlap, whichever
 *       started first;</li>
 *   <li>{@code useAfterClose}: an operation starts after another thread's teardown finished.</li>
 * </ul>
 *
 * <p>It errs toward silence. Records on one thread never pair with each other: a {@code close()}
 * that flushes through the resource's own operations, or a thread that closes twice, is a
 * sequential matter, not a race. Records from two rounds never pair either, since the runner
 * orders rounds (#698). A resource whose contract is to be closed to unblock a reader, such as a
 * {@code Socket} closed under a blocked {@code read()}, overlaps by design: do not record that
 * operation. Past {@value #MAX_EVENTS_PER_ROUND} records per resource in one round, the rest are
 * counted in {@link #droppedEvents()} and judged as never made, and a thread whose operation end
 * was dropped is judged as inside no operation when the round's first close starts, so the cap only
 * ever misses a finding.
 *
 * <p>With the agent attached and {@code collections=true}, a {@code ZipFile} or {@code JarFile} needs
 * no recording (#2180): every woven call to its operations ({@code getEntry},
 * {@code getInputStream}, {@code entries}, {@code stream}, {@code size}, {@code getComment},
 * {@code getJarEntry}, {@code getManifest}) and to its {@code close()} is bracketed by the library.
 * Its close is the JDK's, idempotent by the {@code Closeable} contract, so only an operation that
 * overlaps or follows another thread's close is reported for it. A {@code Deflater} or
 * {@code Inflater} is bracketed the same way (#2200): its {@code setInput}, {@code deflate} or
 * {@code inflate}, {@code finish} and {@code reset}, with {@code end()} as its idempotent close; so is a
 * {@code RandomAccessFile} (#2206), whose reads, writes, position and length calls fail once another
 * thread has closed it, and a {@code Scanner}, whose {@code hasNext}, {@code next}, {@code hasNextLine},
 * {@code nextLine} and {@code int} and {@code long} reads throw {@code IllegalStateException} then, and a
 * {@code Formatter}, whose {@code format}, {@code flush}, {@code out}, {@code locale} and {@code toString}
 * throw {@code FormatterClosedException}. A resource of your own keeps its
 * record calls: a woven call site cannot tell a close that won its gate from one that returned at
 * it, so the gated twin would fire too.
 *
 * <p>Usage inside {@code @AsyncTest(includes = DetectorType.CONCURRENT_CLOSE_RACE)}:
 * <pre>{@code
 * var d = AsyncTestContext.concurrentCloseRaceDetector();
 * d.recordOperationStart(channel, "read");   // inside read(), after the open check
 * d.recordOperationEnd(channel);
 * d.recordCloseStart(channel);               // inside close(), after winning the closed flag
 * d.recordCloseEnd(channel);
 * }</pre>
 *
 * @since 1.16.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER,
    note = "Per-resource state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector; "
        + "records go on a ConcurrentLinkedQueue bounded by an AtomicInteger, each numbered from one "
        + "AtomicLong, and are replayed in that order only after the round's workers have finished "
        + "(markInvocationStart) or on a copy (analyze), so pairing never depends on a clock.")
@AITestDriven(
    framework = {AITestDriven.Framework.JUNIT_5},
    coverageGoal = 80,
    testLocation = "src/test/java/se/deversity/asynctest/diagnostics/ConcurrentCloseRaceDetectorTest.java"
)
public final class ConcurrentCloseRaceDetector
        extends AbstractInstanceDetector<ConcurrentCloseRaceDetector.ResourceState>
        implements RoundScoped {

    private static final String REMEDY = "Make close() idempotent and exclusive: let exactly one "
            + "caller win an AtomicBoolean.compareAndSet(false, true) or a lock before tearing down, "
            + "and have every operation check the closed state under the same lock (or hold a "
            + "read lock that close() takes for writing), so no operation runs during or after the "
            + "teardown.";

    /** Records kept per resource in one round; the rest are counted and dropped. */
    static final int MAX_EVENTS_PER_ROUND = 4096;

    private static final String[] ISSUES = {"concurrentClose", "doubleClose", "useDuringClose", "useAfterClose"};
    private static final int CONCURRENT_CLOSE = 0;
    private static final int DOUBLE_CLOSE = 1;
    private static final int USE_DURING_CLOSE = 2;
    private static final int USE_AFTER_CLOSE = 3;

    enum Kind { OP_START, OP_END, CLOSE_START, CLOSE_END }

    /** One record, numbered from the detector's sequence. */
    record Event(Kind kind, long seq, long threadId, String thread, @Nullable String operation) { }

    /** What one kind of finding has seen so far on a resource. */
    static final class Tally {
        int count;
        @Nullable String last;
        @Nullable String operation;

        void add(String description, @Nullable String op) {
            count++;
            last = description;
            if (op != null) {
                operation = op;
            }
        }

        void addAll(Tally other) {
            if (other.count == 0) {
                return;
            }
            count += other.count;
            last = other.last;
            if (other.operation != null) {
                operation = other.operation;
            }
        }
    }

    static final class ResourceState {
        final String label;
        /**
         * Set once a close of this resource was recorded as idempotent by contract: its closes are
         * then judged against operations only, never against each other.
         */
        volatile boolean closeIdempotent;
        final Queue<Event> events = new ConcurrentLinkedQueue<>();
        final AtomicInteger eventCount = new AtomicInteger();
        /**
         * Set by a close recorded in the current round: past the cap, records are then kept up to
         * twice it, so a long operation loop cannot drop the close and the use after it (#2200 review).
         */
        volatile boolean closedInRound;
        /** Threads with an operation end dropped in the current round, before any close was recorded. */
        final Set<Long> lostEnds = ConcurrentHashMap.newKeySet();
        /** The findings of rounds already closed; written on the runner thread between rounds. */
        final Tally[] closed = newTallies();

        /**
         * Whether the resource is a JDK {@code ZipFile}, {@code Deflater}, {@code Inflater},
         * {@code RandomAccessFile}, {@code Scanner} or {@code Formatter}, whose operations and close the agent brackets at the call itself
         * (#2180, #2200, #2206): its findings are
         * graded {@code OBSERVED}, every other resource's {@code ASSERTED}, since a test placed its
         * spans.
         */
        final boolean wovenType;

        ResourceState(String label, boolean wovenType) {
            this.label = label;
            this.wovenType = wovenType;
        }

        synchronized boolean hasFindings() {
            for (Tally t : closed) {
                if (t.count > 0) {
                    return true;
                }
            }
            return false;
        }
    }

    private final AtomicLong sequence = new AtomicLong();
    private final LongAdder dropped = new LongAdder();

    @Override
    ResourceState newState(Object instance, String label) {
        Class<?> type = instance.getClass();
        return new ResourceState(label, instance instanceof java.util.zip.ZipFile
                || type == java.util.zip.Deflater.class || type == java.util.zip.Inflater.class
                || type == java.io.RandomAccessFile.class || type == java.util.Scanner.class
                || type == java.util.Formatter.class);
    }

    @Override
    boolean keepsAfterCollection(ResourceState state) {
        return state.hasFindings();
    }

    /**
     * Records that the calling thread began {@code operation} on {@code resource}, after the
     * resource's own open check.
     *
     * @param resource  the resource, by identity; {@code null} records nothing
     * @param operation a name for the operation, for the report; {@code null} reads as "operation"
     */
    public void recordOperationStart(@Nullable Object resource, @Nullable String operation) {
        record(resource, Kind.OP_START, operation == null ? "operation" : operation);
    }

    /**
     * Records that the calling thread's innermost operation on {@code resource} ended.
     *
     * @param resource the resource, by identity; {@code null} records nothing
     */
    public void recordOperationEnd(@Nullable Object resource) {
        record(resource, Kind.OP_END, null);
    }

    /**
     * Records that the calling thread began tearing {@code resource} down, after winning whatever
     * makes its close idempotent.
     *
     * @param resource the resource, by identity; {@code null} records nothing
     */
    public void recordCloseStart(@Nullable Object resource) {
        record(resource, Kind.CLOSE_START, null);
    }

    /**
     * Records that the calling thread began closing {@code resource}, a resource whose own close is
     * idempotent by contract, as a JDK {@code Closeable}'s is: every close call is
     * recorded, gate or no gate, and the resource's closes are judged against its operations only,
     * never against each other (#2180), so two closes that race inside a close the JDK does not make
     * exclusive ({@code Scanner}, {@code Formatter}) are not reported. Pair it with
     * {@link #recordCloseEnd(Object)}.
     *
     * @param resource the resource, by identity; {@code null} records nothing
     */
    public void recordIdempotentCloseStart(@Nullable Object resource) {
        if (resource == null) {
            return;
        }
        stateFor(resource, null).closeIdempotent = true;
        record(resource, Kind.CLOSE_START, null);
    }

    /**
     * Records that the calling thread finished tearing {@code resource} down.
     *
     * @param resource the resource, by identity; {@code null} records nothing
     */
    public void recordCloseEnd(@Nullable Object resource) {
        record(resource, Kind.CLOSE_END, null);
    }

    private void record(@Nullable Object resource, Kind kind, @Nullable String operation) {
        if (resource == null) {
            return;
        }
        ResourceState state = stateFor(resource, null);
        if (kind == Kind.CLOSE_START || kind == Kind.CLOSE_END) {
            state.closedInRound = true;
        }
        Thread self = Thread.currentThread();
        int count = state.eventCount.incrementAndGet();
        if (count > MAX_EVENTS_PER_ROUND && (!state.closedInRound || count > 2 * MAX_EVENTS_PER_ROUND)) {
            state.eventCount.decrementAndGet();
            dropped.increment();
            // The end's start may have been kept: it would read as in flight for the rest of the
            // round, and a later, correctly ordered close as racing it (#2206 review). Past twice
            // the cap no close is kept either, so an end lost there has nothing left to mislead.
            if (kind == Kind.OP_END && !state.closedInRound) {
                SelfGuard.addThreadId(state.lostEnds, self.threadId());
            }
            return;
        }
        state.events.add(new Event(kind, sequence.incrementAndGet(), self.threadId(), self.getName(), operation));
    }

    /** {@return how many records were dropped past the per-round cap} */
    public long droppedEvents() {
        return dropped.sum();
    }

    /**
     * Judges the round that just ended and starts the next. Runs on the runner thread after every
     * worker of that round has finished, so nothing is recorded while the queue is drained.
     */
    @Override
    public void markInvocationStart() {
        for (ResourceState s : states()) {
            Tally[] round = judge(s.events, s.closeIdempotent, s.lostEnds);
            synchronized (s) {
                for (int i = 0; i < round.length; i++) {
                    s.closed[i].addAll(round[i]);
                }
            }
            s.events.clear();
            s.eventCount.set(0);
            s.closedInRound = false;
            s.lostEnds.clear();
        }
    }

    /**
     * Replays one round's records in sequence order and tallies what overlapped across threads.
     * Unbalanced ends are ignored, and a thread's records never pair with its own. With
     * {@code idempotentClose} two closes are never a finding: the resource's own close runs its
     * teardown once. What the threads in {@code lostEnds} had open when the round's first close
     * started is unknown, so it is taken as nothing.
     */
    private static Tally[] judge(Queue<Event> queue, boolean idempotentClose, Set<Long> lostEnds) {
        Tally[] out = newTallies();
        List<Event> events = new ArrayList<>(queue);
        if (events.isEmpty()) {
            return out;
        }
        events.sort((a, b) -> Long.compare(a.seq(), b.seq()));
        Map<Long, Integer> opDepth = new HashMap<>();
        Map<Long, String> opName = new HashMap<>();
        Map<Long, Integer> closeDepth = new HashMap<>();
        Map<Long, String> names = new HashMap<>();
        Map<Long, String> finishedClosers = new LinkedHashMap<>();
        boolean closeSeen = false;
        for (Event e : events) {
            long t = e.threadId();
            names.put(t, e.thread());
            switch (e.kind()) {
                case OP_START -> {
                    Long closing = other(closeDepth, t);
                    if (closing != null) {
                        out[USE_DURING_CLOSE].add(String.format(
                                "%s started on thread '%s' while thread '%s' was closing it",
                                e.operation(), e.thread(), names.get(closing)), e.operation());
                    } else {
                        String closer = otherKey(finishedClosers, t);
                        if (closer != null) {
                            out[USE_AFTER_CLOSE].add(String.format(
                                    "%s started on thread '%s' after thread '%s' had closed it",
                                    e.operation(), e.thread(), closer), e.operation());
                        }
                    }
                    opDepth.merge(t, 1, Integer::sum);
                    opName.put(t, e.operation());
                }
                case OP_END -> decrement(opDepth, t);
                case CLOSE_START -> {
                    if (!closeSeen) {
                        closeSeen = true;
                        opDepth.keySet().removeAll(lostEnds);
                    }
                    Long closing = other(closeDepth, t);
                    Long operating = other(opDepth, t);
                    // An idempotent close is its own gate: a second one tears nothing down.
                    if (!idempotentClose && closing != null) {
                        out[CONCURRENT_CLOSE].add(String.format(
                                "thread '%s' started closing it while thread '%s' was still closing it",
                                e.thread(), names.get(closing)), null);
                    } else if (!idempotentClose) {
                        String closer = otherKey(finishedClosers, t);
                        if (closer != null) {
                            out[DOUBLE_CLOSE].add(String.format(
                                    "thread '%s' tore it down again after thread '%s' had already closed it",
                                    e.thread(), closer), null);
                        }
                    }
                    if (operating != null) {
                        String op = opName.get(operating);
                        out[USE_DURING_CLOSE].add(String.format(
                                "thread '%s' started closing it while %s was in flight on thread '%s'",
                                e.thread(), op, names.get(operating)), op);
                    }
                    closeDepth.merge(t, 1, Integer::sum);
                }
                default -> { // CLOSE_END
                    if (decrement(closeDepth, t)) {
                        finishedClosers.putIfAbsent(t, e.thread());
                    }
                }
            }
        }
        return out;
    }

    private static Tally[] newTallies() {
        Tally[] t = new Tally[ISSUES.length];
        for (int i = 0; i < t.length; i++) {
            t[i] = new Tally();
        }
        return t;
    }

    /** {@return whether {@code thread} had a matching start, and so the end counts} */
    private static boolean decrement(Map<Long, Integer> depth, long thread) {
        Integer d = depth.remove(thread);
        if (d == null) {
            return false;
        }
        if (d > 1) {
            depth.put(thread, d - 1);
        }
        return true;
    }

    /** {@return the id of a thread other than {@code self} inside a recorded span, or null} */
    private static @Nullable Long other(Map<Long, Integer> depth, long self) {
        for (Long t : depth.keySet()) {
            if (t != self) {
                return t;
            }
        }
        return null;
    }

    private static @Nullable String otherKey(Map<Long, String> closers, long self) {
        for (Map.Entry<Long, String> c : closers.entrySet()) {
            if (c.getKey() != self) {
                return c.getValue();
            }
        }
        return null;
    }

    /**
     * Analyses what has been recorded and builds the report: the rounds already closed, plus the
     * round in progress judged on a copy, so calling this twice gives the same report.
     *
     * @return the findings this detector collected during the run
     */
    public Report analyze() {
        Report r = new Report();
        for (ResourceState s : states()) {
            Tally[] current = judge(s.events, s.closeIdempotent, s.lostEnds);
            Tally[] total = newTallies();
            synchronized (s) {
                for (int i = 0; i < total.length; i++) {
                    total[i].addAll(s.closed[i]);
                }
            }
            for (int i = 0; i < total.length; i++) {
                total[i].addAll(current[i]);
                Tally t = total[i];
                String last = t.last;
                if (t.count == 0 || last == null) {
                    continue;
                }
                String msg = String.format(
                        "%s '%s': %s (%d time(s), last: %s).",
                        headline(i), s.label, consequence(i), t.count, last);
                Map<String, Object> attributes = new LinkedHashMap<>();
                attributes.put("issue", ISSUES[i]);
                attributes.put("resource", s.label);
                attributes.put("count", t.count);
                attributes.put("last", last);
                if (t.operation != null) {
                    attributes.put("operation", t.operation);
                }
                r.violations.add(msg);
                String summary = headline(i) + " " + s.label;
                r.grades.add(s.wovenType
                        ? new GradedFindings.Grade(IssueSeverity.HIGH, TrustTier.FACT, summary,
                                DetectorTrust.Evidence.OBSERVED)
                        : new GradedFindings.Grade(IssueSeverity.HIGH, TrustTier.FACT, summary,
                                DetectorTrust.Evidence.ASSERTED));
                r.structuredViolations.add(new Violation(
                        "ConcurrentCloseRace", IssueSeverity.HIGH, msg, List.of(),
                        Map.copyOf(attributes), Instant.now()));
            }
        }
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    private static String headline(int issue) {
        return switch (issue) {
            case CONCURRENT_CLOSE -> "Concurrent close of";
            case DOUBLE_CLOSE -> "Double close of";
            case USE_DURING_CLOSE -> "Use during close of";
            default -> "Use after close of";
        };
    }

    private static String consequence(int issue) {
        return switch (issue) {
            case CONCURRENT_CLOSE -> "two threads ran the teardown at once, so whatever it frees can be freed twice";
            case DOUBLE_CLOSE -> "the teardown ran on two threads, so whatever it frees was freed twice";
            case USE_DURING_CLOSE -> "an operation and the teardown overlapped on two threads, so the "
                    + "operation can read state the close is freeing";
            default -> "an operation ran against a resource another thread had already torn down";
        };
    }

    /** Clears every recorded resource. */
    public void reset() {
        clearStates();
        dropped.reset();
    }

    /** What {@link #analyze()} found. */
    public static final class Report implements GradedFindings {
        /** Findings as human-readable lines, for the text report. */
        public final List<String> violations = new ArrayList<>();
        /** The same findings as {@link Violation} objects, for machine-readable reports. */
        public final List<Violation> structuredViolations = new ArrayList<>();
        private final List<Grade> grades = new ArrayList<>();

        /**
         * {@return whether there are issues}
         */
        public boolean hasIssues() {
            return !violations.isEmpty();
        }

        /**
         * {@return one grade per finding: HIGH and FACT, on OBSERVED evidence for a ZipFile, Deflater,
         * Inflater, RandomAccessFile, Scanner or Formatter the agent bracketed and on ASSERTED evidence for a resource a test recorded}
         */
        @Override
        public List<Grade> grades() {
            return List.copyOf(grades);
        }

        @Override
        public String toString() {
            return ReportSections.findingsText("CONCURRENT CLOSE RACE", violations, REMEDY);
        }
    }
}
