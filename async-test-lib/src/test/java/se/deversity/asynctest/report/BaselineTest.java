package se.deversity.asynctest.report;
import se.deversity.asynctest.E2E;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.testkit.engine.EngineTestKit;
import org.junit.platform.testkit.engine.Events;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.runner.ConcurrencyRunner;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the known-findings baseline: file parsing, matching, update mode,
 * and end-to-end suppression of the {@code failOn} gate.
 */
@E2E
class BaselineTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void clearSystemProperties() {
        System.clearProperty(Baseline.PATH_PROPERTY);
        System.clearProperty(Baseline.UPDATE_PROPERTY);
    }

    // ---- Unit: parsing & matching ----

    @Test
    void parsesEntriesAndIgnoresCommentsAndBlanks() throws Exception {
        Path file = tempDir.resolve("baseline.txt");
        Files.write(file, List.of(
                "# a comment",
                "",
                "com.example.FooTest#bar | RaceConditionDetector",
                "  com.example.FooTest#baz   |   SharedCollectionDetector  "
        ), StandardCharsets.UTF_8);

        Baseline baseline = Baseline.load(file);

        assertEquals(2, baseline.size());
        assertTrue(baseline.contains("com.example.FooTest#bar", "RaceConditionDetector"));
        assertTrue(baseline.contains("com.example.FooTest#baz", "SharedCollectionDetector"),
                "whitespace around separators must be tolerated");
        assertFalse(baseline.contains("com.example.FooTest#bar", "SharedCollectionDetector"));
    }

    @Test
    void aPerFindingEntryCoversThatFindingAndNoOther() throws Exception {
        Path file = tempDir.resolve("baseline.txt");
        String known = Baseline.fingerprint("  - 'order-checksum' accessed from 2 threads (worker-0, worker-1)");
        Files.write(file, List.of(
                "com.example.FooTest#bar | SharedMessageDigestDetector | " + known,
                "com.example.FooTest#bar|SharedMessageDigestDetector|- a | b"), StandardCharsets.UTF_8);

        Baseline baseline = Baseline.load(file);

        assertTrue(baseline.covers("com.example.FooTest#bar", "SharedMessageDigestDetector", known));
        assertTrue(baseline.covers("com.example.FooTest#bar", "SharedMessageDigestDetector", "- a | b"),
                "spacing around the first two separators is tolerated, and the finding keeps its own");
        assertFalse(baseline.covers("com.example.FooTest#bar", "SharedMessageDigestDetector",
                Baseline.fingerprint("  - 'session-token-hash' accessed from 2 threads (worker-0, worker-1)")));
        assertFalse(baseline.contains("com.example.FooTest#bar", "SharedMessageDigestDetector"),
                "a per-finding entry is not a detector-wide one");
    }

    @Test
    void fingerprintsIgnoreWhatChangesBetweenRuns() {
        String esc = String.valueOf((char) 27);
        assertEquals(
                Baseline.fingerprint(esc + "[33mHIGH" + esc + "[0m 'a' seen by 2 threads (w-0, w-1) in 12ms, lock@1b6d3586"),
                Baseline.fingerprint("HIGH  'a' seen by 7 threads (w-3, w-5) in 250ms, lock@7a81197d"));
        assertFalse(Baseline.fingerprint("'a' seen").equals(Baseline.fingerprint("'b' seen")),
                "the finding's identity survives normalisation");
    }

    @Test
    void missingFileYieldsEmptyBaseline() {
        Baseline baseline = Baseline.load(tempDir.resolve("does-not-exist.txt"));
        assertEquals(0, baseline.size());
        assertFalse(baseline.contains("x#y", "Anything"));
    }

    @Test
    void recordAppendsAndDeduplicates() throws Exception {
        Path file = tempDir.resolve("baseline.txt");
        System.setProperty(Baseline.PATH_PROPERTY, file.toString());

        assertEquals(2, Baseline.record("com.example.FooTest#bar",
                List.of("RaceConditionDetector", "SharedCollectionDetector")));
        assertEquals(0, Baseline.record("com.example.FooTest#bar",
                List.of("RaceConditionDetector")), "duplicate entries must not be re-added");
        assertEquals(1, Baseline.record("com.example.FooTest#other",
                List.of("RaceConditionDetector")));

        Baseline reloaded = Baseline.load(file);
        assertEquals(3, reloaded.size());
        assertTrue(reloaded.contains("com.example.FooTest#other", "RaceConditionDetector"));
    }

    @Test
    void writtenFilesCarryTheFormatVersionAndOlderFilesStillLoad() throws Exception {
        Path file = tempDir.resolve("baseline.txt");
        System.setProperty(Baseline.PATH_PROPERTY, file.toString());
        Baseline.record("com.example.FooTest#bar", List.of("RaceConditionDetector"));

        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        assertTrue(lines.contains("# format-version: " + Baseline.FORMAT_VERSION),
                "a written baseline names its format version so a future incompatible shape can be "
                        + "recognised instead of misread; was:\n" + String.join("\n", lines));

        // A file from before the marker existed (or from another release) is the same format
        // minus the comment, and must keep loading: the marker is a comment, never a gate.
        Path legacy = tempDir.resolve("legacy.txt");
        Files.writeString(legacy,
                "# async-test baseline\ncom.example.FooTest#bar | RaceConditionDetector\n",
                StandardCharsets.UTF_8);
        assertTrue(Baseline.load(legacy).contains("com.example.FooTest#bar", "RaceConditionDetector"),
                "a baseline without a format-version line must load unchanged");

        // A file from a release that knows a newer shape is refused, loudly, naming the fix.
        Path newer = tempDir.resolve("newer.txt");
        Files.writeString(newer, "# format-version: " + (Baseline.READABLE_FORMAT_VERSION + 1)
                + System.lineSeparator() + "com.example.FooTest#bar | RaceConditionDetector"
                + System.lineSeparator(), StandardCharsets.UTF_8);
        IllegalStateException refused = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class, () -> Baseline.load(newer),
                "a baseline from a newer format must not be silently misread");
        assertTrue(refused.getMessage().contains("format-version " + (Baseline.READABLE_FORMAT_VERSION + 1)),
                "the refusal names the version it met; was: " + refused.getMessage());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("#1580: a version-3 fingerprint keeps digits inside a name and still drops counts, ids and line numbers")
    void aVersionThreeFingerprintKeepsDigitsInsideNames() throws Exception {
        Path v3 = tempDir.resolve("v3.txt");
        Files.writeString(v3, "# format-version: 3" + System.lineSeparator(), StandardCharsets.UTF_8);
        Path v2 = tempDir.resolve("v2.txt");
        Files.writeString(v2, "# format-version: 2" + System.lineSeparator(), StandardCharsets.UTF_8);
        String finding = "- SlotFixture@1b6d3586.slot12: written by 4 threads, 40 writes in all, "
                + "first at Slot.java:57 on Thread-7 (pool-3-thread-1), lock2 held";

        assertEquals(List.of("- SlotFixture@#.slot12: written by # threads, # writes in all, "
                        + "first at Slot.java:# on Thread-# (pool-#-thread-#), lock2 held"),
                Baseline.load(v3).fingerprintsOf(finding, List.of()),
                "a digit after a letter, _ or $ is part of a name and is kept");
        assertEquals(List.of(Baseline.fingerprint(finding)), Baseline.load(v2).fingerprintsOf(finding, List.of()),
                "a version-2 file keeps the fingerprint it was recorded with");
    }

    @Test
    @org.junit.jupiter.api.DisplayName("#1580: a version-3 fingerprint drops repeat counts and numbers the JVM hands out in load order")
    void aVersionThreeFingerprintIgnoresNumbersThatChangeBetweenRuns() throws Exception {
        Path v3 = tempDir.resolve("v3.txt");
        Files.writeString(v3, "# format-version: 3" + System.lineSeparator(), StandardCharsets.UTF_8);
        Baseline baseline = Baseline.load(v3);
        for (String[] pair : new String[][] {
                {"blocked in get() (x3)", "blocked in get() (x14)"},
                {"$Proxy12.total raced", "$Proxy7.total raced"},
                {"jdk.proxy2.$Proxy12 raced", "jdk.proxy3.$Proxy9 raced"},
                {"Cart$$Lambda$14 raced", "Cart$$Lambda$231 raced"}}) {
            assertEquals(baseline.fingerprintOf(pair[0]), baseline.fingerprintOf(pair[1]),
                    "the same finding must read the same on every run");
        }
        assertFalse(baseline.fingerprintOf("Cart$1.total").equals(baseline.fingerprintOf("Cart$2.total")),
                "javac numbers anonymous classes in source order, so that digit names the class");
        assertFalse(baseline.fingerprintOf("field (x1Scale)").equals(baseline.fingerprintOf("field (x2Scale)")),
                "only a whole (xN) is a repeat count");
    }

    /** Update mode decides the version once, when there is no entry yet to keep the meaning of. */
    @Test
    void aFileWithEntriesAndNoMarkerStaysInTheOldShapeAndAnEmptyOneDoesNot() throws Exception {
        Path legacy = tempDir.resolve("legacy.txt");
        Files.writeString(legacy, "com.example.FooTest#bar | RaceConditionDetector" + System.lineSeparator(),
                StandardCharsets.UTF_8);
        System.setProperty(Baseline.PATH_PROPERTY, legacy.toString());
        Baseline.record("com.example.FooTest#other", List.of("RaceConditionDetector"));
        assertTrue(Files.readAllLines(legacy, StandardCharsets.UTF_8).contains("# format-version: 2"),
                "its fingerprints are the old shape, so the file must not be marked as the new one");
        assertEquals("slot#", Baseline.load(legacy).fingerprintOf("slot1"));

        Path empty = tempDir.resolve("empty.txt");
        Files.writeString(empty, "# accepted findings" + System.lineSeparator(), StandardCharsets.UTF_8);
        System.setProperty(Baseline.PATH_PROPERTY, empty.toString());
        assertEquals("slot1", Baseline.load(empty).fingerprintOf("slot1"));
        Baseline.record("com.example.FooTest#bar", List.of("RaceConditionDetector"));
        assertTrue(Files.readAllLines(empty, StandardCharsets.UTF_8).contains("# format-version: 3"));
    }

    /** A location can differ from run to run, and files recorded before #1721 hold none. */
    @Test
    void whereAFindingWasUsedIsNotPartOfItsFingerprint() throws Exception {
        String before = "ISSUES:\n    - list (ArrayList): written by 2 threads\n";
        String now = before + "      accessed at: write Cart.add(Cart.java:12); read Cart.get(Cart.java:30)\n";
        assertEquals(Baseline.fingerprints(before, List.of()), Baseline.fingerprints(now, List.of()));
        for (String version : List.of("2", "3")) {
            Path file = tempDir.resolve("v" + version + "-sites.txt");
            Files.writeString(file, "# format-version: " + version + System.lineSeparator(), StandardCharsets.UTF_8);
            Baseline baseline = Baseline.load(file);
            assertEquals(baseline.fingerprintsOf(before, List.of()), baseline.fingerprintsOf(now, List.of()),
                    "format version " + version);
        }
    }

    // ---- Integration: baseline suppresses the failOn gate ----

    /**
     * #1580: a version-3 file accepts the field it recorded and no other whose name differs in a
     * digit. Version 2 turned every digit run into {@code #}, so an entry for {@code slot1} accepted
     * a new race on {@code slot2}.
     */
    @Test
    void aVersionThreeEntryForSlot1DoesNotAcceptSlot2() throws Exception {
        Path file = tempDir.resolve("v3-baseline.txt");
        System.setProperty(Baseline.PATH_PROPERTY, file.toString());
        try {
            SlotFixture.fields = new String[] {"slot1"};
            System.setProperty(Baseline.UPDATE_PROPERTY, "true");
            runFixture(SlotFixture.class).assertStatistics(s -> s.succeeded(1).failed(0));
            System.clearProperty(Baseline.UPDATE_PROPERTY);
            assertTrue(Files.readAllLines(file, StandardCharsets.UTF_8).contains("# format-version: 3"),
                    "a new file is written in version 3");

            runFixture(SlotFixture.class).assertStatistics(s -> s.succeeded(1).failed(0));

            SlotFixture.fields = new String[] {"slot1", "slot2"};
            runFixture(SlotFixture.class).assertStatistics(s -> s.failed(1));
        } finally {
            SlotFixture.fields = new String[] {"slot1"};
        }
    }

    /**
     * #1580, the other direction: a version-2 file keeps meaning what it meant, so upgrading cannot
     * turn a green build red. Its entry for {@code slot1} still accepts {@code slot2}, and recording
     * into it keeps it version 2 (expand-contract, docs/SUPPORT_POLICY.md).
     */
    @Test
    void aVersionTwoFileKeepsItsMeaning() throws Exception {
        Path file = tempDir.resolve("v2-baseline.txt");
        Files.writeString(file, "# format-version: 2" + System.lineSeparator(), StandardCharsets.UTF_8);
        System.setProperty(Baseline.PATH_PROPERTY, file.toString());
        try {
            SlotFixture.fields = new String[] {"slot1"};
            System.setProperty(Baseline.UPDATE_PROPERTY, "true");
            runFixture(SlotFixture.class).assertStatistics(s -> s.succeeded(1).failed(0));
            System.clearProperty(Baseline.UPDATE_PROPERTY);
            assertTrue(Files.readAllLines(file, StandardCharsets.UTF_8).contains("# format-version: 2"),
                    "recording into a version-2 file keeps it version 2");

            SlotFixture.fields = new String[] {"slot1", "slot2"};
            runFixture(SlotFixture.class).assertStatistics(s -> s.succeeded(1).failed(0));
        } finally {
            SlotFixture.fields = new String[] {"slot1"};
        }
    }

    @Test
    void updateModeRecordsFindingsInsteadOfFailing_thenBaselineSuppressesThem() throws Exception {
        Path file = tempDir.resolve("baseline.txt");
        System.setProperty(Baseline.PATH_PROPERTY, file.toString());

        // 1. Without a baseline entry and without update mode, the gate fails the test.
        Events failing = runFixture();
        failing.assertStatistics(s -> s.failed(1));

        // 2. Update mode: same run passes and records the finding.
        System.setProperty(Baseline.UPDATE_PROPERTY, "true");
        Events recording = runFixture();
        recording.assertStatistics(s -> s.succeeded(1).failed(0));
        assertTrue(Files.exists(file), "update mode must create the baseline file");
        assertTrue(Baseline.load(file).size() > 0, "update mode must record the finding");

        // 3. Update mode off again: the recorded baseline suppresses the finding.
        System.clearProperty(Baseline.UPDATE_PROPERTY);
        Events suppressed = runFixture();
        suppressed.assertStatistics(s -> s.succeeded(1).failed(0));
    }

    /**
     * Accepting one known finding must not accept every finding its detector reports later.
     *
     * <p>The baseline used to be keyed on test id plus detector name alone, so recording one shared
     * digest silenced a second, unrelated shared digest the same test started leaking afterwards:
     * the new finding never printed and never failed. That is the failure a baseline exists to
     * prevent, turned around.
     */
    @Test
    void aBaselinedFindingDoesNotSuppressANewFindingFromTheSameDetector() throws Exception {
        Path file = tempDir.resolve("baseline.txt");
        System.setProperty(Baseline.PATH_PROPERTY, file.toString());
        TwoFindingFixture.secondFinding = false;
        try {
            System.setProperty(Baseline.UPDATE_PROPERTY, "true");
            runFixture(TwoFindingFixture.class).assertStatistics(s -> s.succeeded(1).failed(0));
            System.clearProperty(Baseline.UPDATE_PROPERTY);

            runFixture(TwoFindingFixture.class).assertStatistics(s -> s.succeeded(1).failed(0));

            TwoFindingFixture.secondFinding = true;
            runFixture(TwoFindingFixture.class).assertStatistics(s -> s.failed(1));
        } finally {
            TwoFindingFixture.secondFinding = false;
        }
    }

    /**
     * A baseline written by an earlier release names the detector only. It must keep suppressing
     * everything that detector reports in that test, new findings included: changing what an
     * existing file accepts would turn a green build red on upgrade.
     */
    @Test
    void aDetectorWideEntryFromAnOlderFileStillSuppressesEveryFindingOfThatDetector() throws Exception {
        Path file = tempDir.resolve("legacy-baseline.txt");
        Files.writeString(file, TwoFindingFixture.class.getName() + "#sharedDigestsAcrossThreads"
                + " | SharedMessageDigestDetector" + System.lineSeparator(), StandardCharsets.UTF_8);
        System.setProperty(Baseline.PATH_PROPERTY, file.toString());
        TwoFindingFixture.secondFinding = true;
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        ch.qos.logback.classic.Logger runnerLog = context.getLogger(ConcurrencyRunner.class);
        Level previousLevel = runnerLog.getLevel();
        runnerLog.setLevel(Level.INFO);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.setContext(context);
        appender.start();
        runnerLog.addAppender(appender);
        try {
            runFixture(TwoFindingFixture.class).assertStatistics(s -> s.succeeded(1).failed(0));
        } finally {
            TwoFindingFixture.secondFinding = false;
            runnerLog.detachAppender(appender);
            appender.stop();
            runnerLog.setLevel(previousLevel);
        }
        assertTrue(appender.list.stream().anyMatch(event -> event.getLevel() == Level.INFO
                        && event.getFormattedMessage().startsWith("baseline.detector-wide.suppressed ")
                        && event.getFormattedMessage().contains("detector=SharedMessageDigestDetector")),
                "a detector-wide entry hiding findings must say so at INFO; logged: "
                        + appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList());
    }

    private static Events runFixture(Class<?> fixture) {
        return EngineTestKit.engine("junit-jupiter")
                .selectors(DiscoverySelectors.selectClass(fixture))
                .execute()
                .testEvents();
    }

    private static Events runFixture() {
        return EngineTestKit.engine("junit-jupiter")
                .selectors(DiscoverySelectors.selectClass(BaselinedFixture.class))
                .execute()
                .testEvents();
    }

    private static MessageDigest sharedDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Shares one digest always, and a second, unrelated one when {@link #secondFinding} is set. */
    static class TwoFindingFixture {
        static volatile boolean secondFinding;
        private final MessageDigest first = sharedDigest();
        private final MessageDigest second = sharedDigest();

        @AsyncTest(threads = 2, invocations = 2, timeoutMs = 10_000,
                includes = {DetectorType.SHARED_MESSAGE_DIGEST},
                failOn = FailOn.HIGH, licenseMockMode = true)
        void sharedDigestsAcrossThreads() {
            AsyncTestContext.sharedMessageDigestDetector()
                    .recordAccess(first, "order-checksum", Thread.currentThread());
            if (secondFinding) {
                AsyncTestContext.sharedMessageDigestDetector()
                        .recordAccess(second, "session-token-hash", Thread.currentThread());
            }
        }
    }

    /** Races each field in {@link #fields} with no lock. */
    static class SlotFixture {
        static volatile String[] fields = {"slot1"};

        @AsyncTest(threads = 4, invocations = 10, timeoutMs = 10_000,
                includes = DetectorType.RACE_CONDITIONS, failOn = FailOn.LOW, licenseMockMode = true)
        void race() {
            for (String field : fields) {
                AsyncTestContext.get().sharedRaceConditionDetector().recordFieldWrite(this, field);
            }
        }
    }

    static class BaselinedFixture {
        private final MessageDigest shared = sharedDigest();

        @AsyncTest(threads = 2, invocations = 2, timeoutMs = 10_000,
                includes = {DetectorType.SHARED_MESSAGE_DIGEST},
                failOn = FailOn.HIGH, licenseMockMode = true)
        void sharedDigestAcrossThreads() {
            AsyncTestContext.sharedMessageDigestDetector()
                    .recordAccess(shared, "shared-sha256", Thread.currentThread());
        }
    }
}
