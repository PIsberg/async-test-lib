package se.deversity.asynctest.diagnostics;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Reports a file a thread wrote because of what it had found there, after another thread had written
 * that file in between (#2034, #1975).
 *
 * <p>Two shapes, both judged per round and per path:
 *
 * <ul>
 *   <li><strong>Stale absence.</strong> {@code if (!Files.exists(f)) Files.copy(in, f)}: both threads
 *       find no file, and both write it in place. A third that looks meanwhile finds half a file.</li>
 *   <li><strong>Lost update.</strong> A thread reads the file, another writes it, and the first
 *       writes it back without the other's change.</li>
 * </ul>
 *
 * <p>The order is the evidence, so no lock has to be known: whatever guards the check and the write
 * together, a monitor, a {@code FileLock} or one thread per file, keeps every other write out of the
 * gap. Silent by design: an append, a {@code CREATE_NEW}, a copy or a move that refuses to replace, since
 * each decides in the file system itself, and after an absence also a move into place, which shows
 * readers the old file or the new one and never half of either.
 *
 * <p>Usage inside {@code @AsyncTest(includes = DetectorType.FILE_CHECK_THEN_ACT)}:
 * <pre>{@code
 * var detector = AsyncTestContext.fileCheckThenActDetector();
 * if (!Files.exists(model)) {
 *     detector.recordCheckedAbsent(model);
 *     byte[] bytes = download();
 *     detector.recordWrite(model);
 *     Files.write(model, bytes);
 * }
 * }</pre>
 *
 * @since 1.17.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER, note = "Events of the current round go on a ConcurrentLinkedQueue bounded by an AtomicInteger, each numbered from one AtomicLong. A round is judged on the runner thread in markInvocationStart, after its workers finished, or on a copy in analyze(); findings are counters in a ConcurrentHashMap.")
@AITestDriven(testLocation = "src/test/java/se/deversity/asynctest/diagnostics/FileCheckThenActDetectorTest.java", framework = {AITestDriven.Framework.JUNIT_5}, coverageGoal = 80)
public final class FileCheckThenActDetector implements RoundScoped {

    /** Events kept per round; past it they are dropped. */
    static final int MAX_EVENTS_PER_ROUND = 4096;

    private static final String REMEDY = "write to a temporary file in the same directory and publish it with "
            + "Files.move(temp, file, ATOMIC_MOVE), or claim the name with StandardOpenOption.CREATE_NEW; for a read "
            + "and a write back, hold one lock over both.";

    private enum Kind { ABSENT, READ, WRITE }

    /**
     * One call on a file. {@code start} and {@code end} are its place in the run's order.
     *
     * @param onAbsence whether the write is wrong when the file had appeared since the check
     * @param onRead    whether the write is wrong when the file had changed since the read
     * @param done      whether the call changed the file, rather than failing
     */
    private record Event(Kind kind, Thread thread, Path file, long start, long end,
                         boolean onAbsence, boolean onRead, boolean done, String place) {
    }

    /** One finding: which of the two shapes, on which file name, written where. */
    private record Finding(boolean lostUpdate, String fileName, String place) {
    }

    private final AtomicLong order = new AtomicLong();
    private final Queue<Event> round = new ConcurrentLinkedQueue<>();
    private final AtomicInteger roundSize = new AtomicInteger();
    private final Map<Finding, AtomicInteger> judged = new ConcurrentHashMap<>();

    /**
     * Records that the calling thread asked whether {@code file} exists and was told it does not.
     *
     * @param file the file; {@code null} is ignored
     */
    public void recordCheckedAbsent(@Nullable Path file) {
        recordObservedAbsent(file, moment());
    }

    /**
     * Records that the calling thread has read {@code file}.
     *
     * @param file the file; {@code null} is ignored
     */
    public void recordRead(@Nullable Path file) {
        long now = moment();
        add(Kind.READ, file, now, now, false, false, true);
    }

    /**
     * Records that the calling thread is about to write {@code file} in place, replacing what is there.
     *
     * @param file the file; {@code null} is ignored
     */
    public void recordWrite(@Nullable Path file) {
        recordObservedWrite(file, moment(), true, true, true);
    }

    /** {@return a moment in the run's order, for a hook to take before the call it records after} */
    @API(status = Status.INTERNAL)
    public long moment() {
        return order.incrementAndGet();
    }

    /**
     * An existence check the agent saw answer no.
     *
     * @param file   the file; {@code null} is ignored
     * @param before the {@link #moment()} taken before the check
     */
    @API(status = Status.INTERNAL)
    public void recordObservedAbsent(@Nullable Path file, long before) {
        add(Kind.ABSENT, file, before, before, false, false, true);
    }

    /**
     * A write the agent saw end. One that failed still acted on what its thread had found, and a file
     * that had appeared meanwhile is a common reason to fail; it changed nothing for anyone else.
     *
     * @param file     the file; {@code null} is ignored
     * @param start    the {@link #moment()} taken before the write
     * @param inPlace  whether readers could see the file half written
     * @param replaces whether it replaces a file that exists, rather than refusing or adding to it
     * @param done     whether it succeeded
     */
    @API(status = Status.INTERNAL)
    public void recordObservedWrite(@Nullable Path file, long start, boolean inPlace, boolean replaces,
                                    boolean done) {
        add(Kind.WRITE, file, start, moment(), inPlace && replaces, replaces && done, done);
    }

    /**
     * Withdraws the write the calling thread recorded on {@code file} from {@code start}: the agent saw
     * it was an open of an empty file to lock it, which wrote nothing (#2242 review).
     *
     * @param file  the file; {@code null} is ignored
     * @param start the {@link #moment()} the write was recorded with
     */
    @API(status = Status.INTERNAL)
    public void withdrawWrite(@Nullable Path file, long start) {
        if (file == null) {
            return;
        }
        Path normalized = file.toAbsolutePath().normalize();
        Thread self = Thread.currentThread();
        if (round.removeIf(e -> e.kind() == Kind.WRITE && e.thread() == self // NOPMD CompareObjectsWithEquals - this very thread
                && e.start() == start
                && e.file().equals(normalized))) {
            roundSize.decrementAndGet();
        }
    }

    private void add(Kind kind, @Nullable Path file, long start, long end, boolean onAbsence, boolean onRead,
                     boolean done) {
        if (file == null) {
            return;
        }
        if (roundSize.incrementAndGet() > MAX_EVENTS_PER_ROUND) {
            roundSize.decrementAndGet();
            return;
        }
        String place = onAbsence || onRead ? SiteCapture.capture().map(SiteCapture.Site::render).orElse("an unknown place") : "";
        round.add(new Event(kind, Thread.currentThread(), file.toAbsolutePath().normalize(), start, end,
                onAbsence, onRead, done, place));
    }

    /** Judges the round that just ended and starts a new one. */
    @Override
    public void markInvocationStart() {
        List<Event> ended = new ArrayList<>(round);
        round.clear();
        roundSize.set(0);
        judge(ended, judged);
    }

    private static void judge(List<Event> events, Map<Finding, AtomicInteger> into) {
        Map<Path, List<Event>> byFile = new LinkedHashMap<>();
        for (Event e : events) {
            byFile.computeIfAbsent(e.file(), f -> new ArrayList<>()).add(e);
        }
        for (Map.Entry<Path, List<Event>> entry : byFile.entrySet()) {
            List<Event> onFile = entry.getValue();
            onFile.sort(Comparator.comparingLong(Event::start));
            Map<Thread, Event> found = new LinkedHashMap<>(); // what each thread last found, until it writes
            for (Event e : onFile) {
                if (e.kind() != Kind.WRITE) {
                    found.put(e.thread(), e);
                    continue;
                }
                Event basis = found.remove(e.thread());
                if (basis != null && (basis.kind() == Kind.ABSENT ? e.onAbsence() : e.onRead())
                        && writtenBetween(onFile, basis, e)) {
                    Path name = entry.getKey().getFileName();
                    into.computeIfAbsent(new Finding(basis.kind() == Kind.READ,
                                    name == null ? entry.getKey().toString() : name.toString(), e.place()),
                            f -> new AtomicInteger()).incrementAndGet();
                }
            }
        }
    }

    /**
     * {@return whether another thread's write made what {@code basis} found stale before {@code act}}
     *
     * <p>A check that answered "absent" ran before any write that had not ended when the check began
     * could finish, so such a write counts. A read may have seen a write that overlapped it, so for a
     * read the write must have begun after the read was done. A failed act is placed where it failed,
     * since that is when it met the other thread's file.
     */
    private static boolean writtenBetween(List<Event> onFile, Event basis, Event act) {
        long acted = act.done() ? act.start() : act.end();
        for (Event other : onFile) {
            if (other.kind() == Kind.WRITE && other.done() && !other.thread().equals(act.thread())
                    && other.start() < acted
                    && (basis.kind() == Kind.ABSENT ? other.end() > basis.start() : other.start() > basis.end())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Judges what was recorded, the current round included.
     *
     * @return the writes that rested on a stale check or read
     */
    public Report analyze() {
        Map<Finding, AtomicInteger> all = new LinkedHashMap<>();
        judged.forEach((finding, count) -> all.put(finding, new AtomicInteger(count.get())));
        judge(new ArrayList<>(round), all);
        Report r = new Report();
        all.entrySet().stream()
                .sorted(Map.Entry.comparingByKey(Comparator.comparing(Finding::toString)))
                .forEach(e -> {
                    Finding f = e.getKey();
                    int times = e.getValue().get();
                    String what = f.lostUpdate()
                            ? "had read the file before another thread wrote it, so the other thread's change is lost"
                            : "had found no file there, but another thread wrote it in between, so the file is "
                                    + "written twice in place or this write fails, and a reader can find half of it";
                    ReportSections.addFinding(r.violations, r.structuredViolations, "FileCheckThenAct",
                            IssueSeverity.MEDIUM,
                            String.format("%s: the write at %s %s (%d time%s).", f.fileName(), f.place(), what,
                                    times, times == 1 ? "" : "s"),
                            Map.of("issue", f.lostUpdate() ? "lostUpdate" : "staleAbsence", "file", f.fileName(),
                                    "location", f.place(), "count", times));
                });
        return DetectorFailurePolicy.checkedReport(this, r);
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
            return ReportSections.findingsText("FILE CHECK THEN ACT", violations, REMEDY);
        }
    }
}
