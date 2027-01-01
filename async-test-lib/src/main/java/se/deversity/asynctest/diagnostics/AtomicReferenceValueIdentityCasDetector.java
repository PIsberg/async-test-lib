package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.Period;
import java.time.Year;
import java.time.YearMonth;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Reports a compare-and-set that failed on an equal value, because an {@code AtomicReference} compares the object and
 * not what it says (#2332).
 *
 * <pre>{@code
 * AtomicReference<Integer> count = new AtomicReference<>(1000);
 * count.compareAndSet(1000, 1001);   // false: two boxes of the same number
 * }</pre>
 *
 * <p>With small numbers and literals the same code works, since {@code Integer.valueOf} hands out one object for each
 * number up to 127 and equal literals are one object. So it passes its tests, and loses updates or retries for good once
 * the numbers grow or the text comes out of a file.
 *
 * <p>Not every failure on an equal value is that. A correct loop expects the object it has just read, and still fails
 * when another thread stores an equal one in between. So the detector keeps what was ever in a reference, and reports
 * a swap only when the object it expected never was: then it cannot have been read there, and no retry with it wins.
 *
 * <p>Only the JDK's own value types are looked at: the boxes, {@code String}, {@code BigInteger}, {@code BigDecimal},
 * {@code UUID}, the {@code java.time} values and an {@code Optional} of one of these. Calling the {@code equals} of the
 * program's own class would run its code where it did not ask for it.
 *
 * <p>With the agent every woven {@code AtomicReference}, {@code AtomicReferenceArray}, {@code AtomicStampedReference}
 * and {@code AtomicMarkableReference} is watched. Without it, in an
 * {@code @AsyncTest(includes = DetectorType.ATOMIC_REFERENCE_VALUE_IDENTITY_CAS)}:
 * <pre>{@code
 * var detector = AsyncTestContext.atomicReferenceValueIdentityCasDetector();
 * detector.recordInReference(count.get());
 * if (!count.compareAndSet(expected, next)) {
 *     detector.recordRefused("AtomicReference", expected, count.get());
 * }
 * }</pre>
 *
 * @since 1.17.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER, note = "What was in a reference is a concurrent identity set, and has to be recorded before the store that puts it there or takes it out: recorded after, another thread's correct retry could fail on it before it is known.")
@AITestDriven(testLocation = "src/test/java/se/deversity/asynctest/diagnostics/AtomicReferenceValueIdentityCasDetectorTest.java", framework = {AITestDriven.Framework.JUNIT_5}, coverageGoal = 80)
public final class AtomicReferenceValueIdentityCasDetector {

    private static final String REMEDY = "expect the very object get() returned, or let updateAndGet do that; for a "
            + "number use AtomicInteger or AtomicLong, and for a state an enum, whose constants are one object each.";

    /** Types whose equal instances may be different objects, and whose {@code equals} runs no code of the program. */
    private static final Set<Class<?>> VALUES = Set.of(
            Integer.class, Long.class, Short.class, Byte.class, Character.class, Boolean.class, Double.class, Float.class,
            String.class, BigInteger.class, BigDecimal.class, UUID.class,
            OptionalInt.class, OptionalLong.class, OptionalDouble.class,
            Instant.class, Duration.class, Period.class, LocalDate.class, LocalTime.class, LocalDateTime.class,
            OffsetDateTime.class, ZonedDateTime.class, Year.class, YearMonth.class);

    /** After this many different objects nothing more is judged: what is not kept cannot be called unknown. */
    static final int MAX_KNOWN = 100_000;

    /** At most this many distinct findings are kept. */
    private static final int MAX_KEPT = 256;

    /** One finding: what refused which type, and where. */
    private record Found(String reference, String type, String place) {
    }

    /** How often one was seen, and where last. */
    private static final class Seen {
        final LongAdder times = new LongAdder();
        volatile SiteCapture.@Nullable Site site;
    }

    private final Set<Object> known = IdentityMap.newKeySet();
    private volatile boolean full;
    private final Map<Found, Seen> found = new ConcurrentHashMap<>();

    /**
     * Records that {@code value} was read from a reference or is about to be stored in one, so a swap may expect it.
     *
     * @param value what is in the reference; {@code null} and other than a JDK value type are ignored
     */
    public void recordInReference(@Nullable Object value) {
        if (value == null || full || !isValue(value)) {
            return;
        }
        known.add(value);
        if (known.size() > MAX_KNOWN) {
            full = true;
            known.clear();
        }
    }

    /**
     * Records a compare-and-set that did not swap.
     *
     * @param reference what refused it, for the report: {@code AtomicReference}, say
     * @param expected  the object the call expected
     * @param actual    the object that is there
     */
    @SuppressWarnings("ReferenceEquality") // the reference compares by identity
    public void recordRefused(String reference, @Nullable Object expected, @Nullable Object actual) {
        if (expected == null || actual == null || expected == actual // NOPMD CompareObjectsWithEquals - identity
                || !isValue(expected) || !expected.equals(actual) || full || known.contains(expected)) {
            return;
        }
        SiteCapture.Site site = SiteCapture.capture().orElse(null);
        Found one = new Found(reference, expected.getClass().getSimpleName(), site == null ? "an unknown place" : site.render());
        Seen seen = found.get(one);
        if (seen == null) {
            if (found.size() >= MAX_KEPT) {
                return;
            }
            seen = found.computeIfAbsent(one, first -> new Seen());
        }
        seen.site = site;
        seen.times.increment();
    }

    private static boolean isValue(Object object) {
        return VALUES.contains(object.getClass())
                || (object instanceof Optional<?> optional && (optional.isEmpty() || isValue(optional.get())));
    }

    /**
     * Judges the swaps recorded during the run.
     *
     * @return the ones that failed on an equal value the program cannot have read there
     */
    public Report analyze() {
        Report r = new Report();
        found.entrySet().stream()
                .sorted(Map.Entry.comparingByKey(Comparator.comparing(Found::toString)))
                .forEach(entry -> add(r, entry.getKey(), entry.getValue()));
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    private static void add(Report r, Found one, Seen seen) {
        long times = seen.times.sum();
        // The type and not the value: a String may be a password.
        String message = String.format("a compare-and-set of an %s<%s> at %s failed %d time%s although the value there equals the "
                        + "one expected. They are two objects, and the one expected was never in a reference, so it was not "
                        + "read from one and no retry with it succeeds.",
                one.reference, one.type, one.place, times, times == 1 ? "" : "s");
        r.violations.add(message);
        SiteCapture.Site site = seen.site;
        r.structuredViolations.add(new Violation("AtomicReferenceValueIdentityCas", IssueSeverity.HIGH, message,
                site == null ? List.of() : List.of(site),
                Map.of("reference", one.reference, "valueType", one.type, "location", one.place, "times", times),
                Instant.now()));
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
            return ReportSections.findingsText("COMPARE-AND-SET BY VALUE", violations, REMEDY);
        }
    }
}
