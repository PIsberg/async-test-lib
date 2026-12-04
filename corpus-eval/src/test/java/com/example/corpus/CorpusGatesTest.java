package com.example.corpus;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.opentest4j.AssertionFailedError;

import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.diagnostics.DetectorFeed;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.diagnostics.TrustTier;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Shows that {@link CorpusGates} can fail, one gate at a time.
 *
 * <p>Every number this module publishes is trusted because a gate would have caught it being
 * wrong, and nothing checked that any gate could catch anything. A gate here is a stream filtered
 * down to a list that must be empty, which is the shape that passes silently once the filter stops
 * matching: rename what a {@code Violation} carries as its detector, or change how a subject is
 * attributed, and several of these would go green over an input they exist to reject. The lanes
 * cannot notice, because a lane that is behaving produces exactly the input a broken gate also
 * accepts.
 *
 * <p>The module recognised this once by hand already:
 * {@code everyCorpusBackedVerdictResolvesToItsPair} asserts {@code lines > 0} with the message
 * "this gate passed by reading nothing". This class is that idea applied to every gate whose input
 * can be synthesised.
 *
 * <p>Each test feeds one gate the minimal input it must reject and asserts it throws. Where the
 * gate is meant to be selective rather than absolute, a second test feeds it the neighbouring
 * input it must accept: a gate that throws on everything is no more use than one that throws on
 * nothing, and only the pair tells them apart.
 *
 * <p>All gates whose input can be synthesised, including the gates parameterized to take
 * their subjects, source, or execution parameters, are covered in both failing and accepting
 * directions.
 *
 * <p>It runs in the agent-on lane because it needs no measurement, only the gate code and the
 * static corpus. That the agent is attached in that fork is itself used once, by the test that
 * holds the control lane's attachment gate to rejecting an attached JVM.
 */
class CorpusGatesTest {

    // --- Quiescence after the last subject ------------------------------------------------------

    @Test
    @DisplayName("a subject that keeps publishing after the run fails the quiescence gate")
    void eventsAfterTheLastSubjectFailQuiescence() {
        // A TimedSemaphore timer left running published 430 events in this window on JDK 26.
        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.nothingPublishesAfterTheLastSubject(1_000L, 1_300L, 250L));
    }

    @Test
    @DisplayName("a tripped quiescence gate names what was running")
    void aTrippedQuiescenceGateCarriesItsDiagnostics() {
        AssertionFailedError failure = assertThrows(AssertionFailedError.class,
                () -> CorpusGates.nothingPublishesAfterTheLastSubject(1_000L, 1_300L, 250L,
                        "{corpus-timer in com.example.Leak.tick=40}"));
        assertTrue(failure.getMessage().contains("corpus-timer in com.example.Leak.tick"),
                "the CI log is the only place a failure of this gate is ever read: " + failure.getMessage());
    }

    @Test
    @DisplayName("the thread sampler reports a busy thread outside platform code")
    void theSamplerSeesABusyThread() throws InterruptedException {
        // Stopped by interrupt, not by a flag: this class is woven, so a loop polling an
        // AtomicBoolean or a volatile spends its time in the library's read hook, and a full
        // corpus run once took 18 of 19 samples there and none in this class.
        Thread busy = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                Math.sqrt(System.nanoTime());
            }
        }, "sampler-probe-7");
        busy.setDaemon(true);
        busy.start();
        try {
            String seen = CorpusGates.threadsInsideNonPlatformCode(20, 2);
            assertTrue(seen.contains("sampler-probe-N in com.example.corpus.CorpusGatesTest"), seen);
        } finally {
            busy.interrupt();
            busy.join(1_000);
        }
    }

    @Test
    @DisplayName("#1480: a RUNNABLE thread whose top frame is native is not named as running")
    void aThreadBlockedInNativeCodeIsNotNamed() {
        // Line number -2 is how a StackTraceElement says "native method".
        StackTraceElement nativeRead = new StackTraceElement("sun.nio.ch.FileDispatcherImpl", "read0", null, -2);
        StackTraceElement caller = new StackTraceElement("org.apache.maven.surefire.api.util.internal.Channels$3",
                "readImpl", "Channels.java", 120);
        assertTrue(CorpusGates.blockedInNativeCode(new StackTraceElement[] {nativeRead, caller}),
                "Surefire's command reader blocked on stdin reports RUNNABLE and publishes nothing (#1480)");
        assertFalse(CorpusGates.blockedInNativeCode(new StackTraceElement[] {caller}),
                "a thread running Java code is still sampled");
        assertFalse(CorpusGates.blockedInNativeCode(new StackTraceElement[0]));
    }

    @Test
    @DisplayName("#1480: the quiet window names the thread that published, with its event count")
    void theWindowNamesTheThreadThatPublished() throws InterruptedException {
        boolean startedHere = !TelemetryRegistry.isRunning();
        if (startedHere) {
            TelemetryRegistry.start();
        }
        try {
            com.example.corpus.unwoven.QuietWindowPublishers publishers =
                    com.example.corpus.unwoven.QuietWindowPublishers.listen();
            Thread publisher = new Thread(() -> {
                long id = Thread.currentThread().threadId();
                for (int i = 0; i < 3; i++) {
                    TelemetryRegistry.recordAccess(id, "QuietWindowProbe.field", true);
                }
            }, "publisher-probe");
            publisher.start();
            publisher.join(5_000);
            String seen = publishers.stop();
            assertTrue(seen.contains("(id " + publisher.threadId() + ")=3"),
                    "the three events the probe published must be credited to its thread id: " + seen);
            assertFalse(seen.contains("async-test-telemetry-drain"),
                    "the drain thread published while counting: the counter is being woven, and each "
                            + "event it counts publishes another (16,356 of 16,369 on #1485's first run). "
                            + "It must stay in a package every lane excludes: " + seen);
        } finally {
            if (startedHere) {
                TelemetryRegistry.stop();
            }
        }
    }

    @Test
    @DisplayName("#1480: events published before the window opened are not credited to it")
    void eventsFromBeforeTheWindowAreNotCounted() throws InterruptedException {
        boolean startedHere = !TelemetryRegistry.isRunning();
        if (startedHere) {
            TelemetryRegistry.start();
        }
        try {
            Thread earlier = new Thread(() -> {
                long id = Thread.currentThread().threadId();
                for (int i = 0; i < 50; i++) {
                    TelemetryRegistry.recordAccess(id, "BeforeTheWindow.field", true);
                }
            }, "before-the-window");
            earlier.start();
            earlier.join(5_000);
            // Still buffered when the window opens: on CI the window read events=0 while crediting
            // main with 21 to 511 events the last subjects had published before it (#1485).
            com.example.corpus.unwoven.QuietWindowPublishers publishers =
                    com.example.corpus.unwoven.QuietWindowPublishers.listen();
            String seen = publishers.stop();
            assertFalse(seen.contains("(id " + earlier.threadId() + ")"),
                    "events published before listen() belong to no window: " + seen);
        } finally {
            if (startedHere) {
                TelemetryRegistry.stop();
            }
        }
    }

    @Test
    @DisplayName("#1480: every lane that attaches the agent excludes the unwoven harness package")
    void everyAgentLineExcludesTheUnwovenPackage() throws java.io.IOException {
        String pom = java.nio.file.Files.readString(java.nio.file.Path.of("pom.xml"));
        java.util.regex.Matcher agentArgs = java.util.regex.Pattern
                .compile("(?:async-test-agent:jar\\}=|<asynctest\\.agent>)([^<\\s]*)").matcher(pom);
        int lanes = 0;
        while (agentArgs.find()) {
            if ("off".equals(agentArgs.group(1))) {
                continue; // the agent-off lanes attach nothing, so there is nothing to weave
            }
            lanes++;
            assertTrue(agentArgs.group(1).contains(com.example.corpus.unwoven.QuietWindowPublishers.UNWOVEN_PREFIX),
                    "an agent line without excludes=..." + com.example.corpus.unwoven.QuietWindowPublishers.UNWOVEN_PREFIX
                            + " weaves the quiet-window counter, which then feeds itself: " + agentArgs.group(1));
        }
        assertTrue(lanes >= 4, "found " + lanes + " agent lines in corpus-eval/pom.xml; the scan is reading nothing");
    }

    @Test
    @DisplayName("the JVM's reference threads are told apart from a thread that only shares a name (#1546)")
    void onlyTheJvmsOwnReferenceThreadsAreLeftOutOfTheWindow() throws InterruptedException {
        Thread finalizer = Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().equals("Finalizer")).findFirst()
                .orElseThrow(() -> new AssertionError("this JVM has no Finalizer thread to check against"));
        assertTrue(com.example.corpus.unwoven.QuietWindowPublishers.isJvmReferenceThread(finalizer),
                "the JVM schedules the Finalizer; no subject owns what it publishes");
        // Daemons both, as the JVM's are, so the group is what tells them apart and not the flag.
        Thread impostor = new Thread(() -> { }, "Finalizer");
        impostor.setDaemon(true);
        Thread timer = new Thread(() -> { }, "corpus-timer");
        timer.setDaemon(true);
        assertFalse(com.example.corpus.unwoven.QuietWindowPublishers.isJvmReferenceThread(impostor),
                "a thread a subject started keeps counting whatever it is called");
        assertFalse(com.example.corpus.unwoven.QuietWindowPublishers.isJvmReferenceThread(timer),
                "a leaked timer is exactly what the window exists to catch");
        assertFalse(com.example.corpus.unwoven.QuietWindowPublishers.isJvmReferenceThread(null),
                "an ended thread cannot be checked, so it counts");
    }

    @Test
    @DisplayName("a counter that stays within the allowance passes the quiescence gate")
    void aQuietWindowPassesQuiescence() {
        assertDoesNotThrow(() -> CorpusGates.nothingPublishesAfterTheLastSubject(1_000L, 1_000L, 250L));
        assertDoesNotThrow(() -> CorpusGates.nothingPublishesAfterTheLastSubject(
                1_000L, 1_000L + CorpusGates.QUIET_WINDOW_ALLOWANCE, 250L));
    }

    @Test
    @DisplayName("one event over the allowance fails the quiescence gate")
    void oneEventOverTheAllowanceFailsQuiescence() {
        // The Surefire command reader that tripped this gate on JDK 25 and 26 published 261 and 271
        // events; with it excluded the window reads 0, so the boundary is pinned where it now is.
        assertThrows(AssertionFailedError.class, () -> CorpusGates.nothingPublishesAfterTheLastSubject(
                1_000L, 1_000L + CorpusGates.QUIET_WINDOW_ALLOWANCE + 1, 250L));
    }
    // --- Attribution -------------------------------------------------------------------------

    @Test
    @DisplayName("a finding attributed to no subject fails the attribution gate")
    void anOrphanFindingFailsAttribution() {
        assertThrows(AssertionFailedError.class, () -> CorpusGates.everyFindingIsAttributed(
                List.of(finding("no_such_subject_exists", someDetectorClass())), List.of()));
    }

    @Test
    @DisplayName("a finding attributed to a real subject passes it")
    void anAttributedFindingPassesAttribution() {
        assertDoesNotThrow(() -> CorpusGates.everyFindingIsAttributed(
                List.of(finding(aSubjectWith(Contract.NOT_THREAD_SAFE).testMethod(),
                        someDetectorClass())), List.of()));
    }

    @Test
    @DisplayName("a recording finding attributed to no row fails the recording attribution gate")
    void anOrphanRecordingFindingFailsAttribution() {
        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.everyRecordingFindingIsAttributed(
                        List.of(finding("no_such_row_exists", someDetectorClass())),
                        CorpusLane.RECORDING));
    }

    // --- False positives ---------------------------------------------------------------------

    @Test
    @DisplayName("a VERDICT/CRITICAL finding on documented-safe code fails the false-positive gate")
    void aVerdictFindingOnSafeCodeFailsTheFalsePositiveGate() {
        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.noFalsePositiveOnDocumentedThreadSafeCode(List.of(
                        finding(aSubjectWith(Contract.THREAD_SAFE).testMethod(),
                                someDetectorClass(), TrustTier.VERDICT, IssueSeverity.CRITICAL))));
    }

    @Test
    @DisplayName("the same finding on documented-unsafe code passes, so the gate reads the contract")
    void theSameFindingOnUnsafeCodePasses() {
        assertDoesNotThrow(
                () -> CorpusGates.noFalsePositiveOnDocumentedThreadSafeCode(List.of(
                        finding(aSubjectWith(Contract.NOT_THREAD_SAFE).testMethod(),
                                someDetectorClass(), TrustTier.VERDICT, IssueSeverity.CRITICAL))));
    }

    // --- Exposure ----------------------------------------------------------------------------

    @Test
    @DisplayName("a detector the feed table cannot feed here fails the exposure gate by reporting")
    void anUnexposedDetectorReportingFailsTheExposureGate() {
        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.everyReportingDetectorWasExposed(
                        List.of(finding(aSubjectWith(Contract.NOT_THREAD_SAFE).testMethod(),
                                DetectorExposure.classOf(unexposedIn(CorpusLane.AGENT_ON)))),
                        CorpusLane.AGENT_ON));
    }

    @Test
    @DisplayName("a detector name the trust table does not know fails it too")
    void anUnknownDetectorNameFailsTheExposureGate() {
        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.everyReportingDetectorWasExposed(
                        List.of(finding(aSubjectWith(Contract.NOT_THREAD_SAFE).testMethod(),
                                "NoSuchDetector")),
                        CorpusLane.AGENT_ON));
    }

    @Test
    @DisplayName("an exposed reporting detector passes the exposure gate")
    void anExposedDetectorReportingPassesTheExposureGate() {
        assertDoesNotThrow(() -> CorpusGates.everyReportingDetectorWasExposed(
                List.of(finding(aSubjectWith(Contract.NOT_THREAD_SAFE).testMethod(),
                        DetectorExposure.classOf(DetectorType.DEADLOCKS))),
                CorpusLane.AGENT_ON));
    }

    // --- Attribution -------------------------------------------------------------------------

    @Test
    @DisplayName("an unresolvable finding subject fails the attribution gate")
    void anOrphanFindingFailsTheAttributionGate() {
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.everyFindingIsAttributed(
                        List.of(finding("orphanSubject", someDetectorClass())), List.of(), id -> null));
    }

    @Test
    @DisplayName("an unresolvable crash subject fails the attribution gate")
    void anOrphanCrashFailsTheAttributionGate() {
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.everyFindingIsAttributed(
                        List.of(), List.of(new CorpusRecorder.Crash("orphanCrash", "java.lang.RuntimeException")), id -> null));
    }

    @Test
    @DisplayName("attributed findings and crashes pass the attribution gate")
    void attributedFindingsAndCrashesPassTheAttributionGate() {
        Subject subject = aSubjectWith(Contract.THREAD_SAFE);
        assertDoesNotThrow(() ->
                CorpusGates.everyFindingIsAttributed(
                        List.of(finding(subject.testMethod(), someDetectorClass())),
                        List.of(new CorpusRecorder.Crash(subject.testMethod(), "java.lang.RuntimeException")),
                        id -> subject));
    }

    @Test
    @DisplayName("an unresolvable recording finding fails the recording attribution gate")
    void anOrphanRecordingFindingFailsTheAttributionGate() {
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.everyRecordingFindingIsAttributed(
                        List.of(finding("orphanRecordingSubject", someDetectorClass())), id -> null));
    }

    @Test
    @DisplayName("attributed recording findings pass the recording attribution gate")
    void attributedRecordingFindingPassesTheAttributionGate() {
        RecordingSubject row = new RecordingSubject("recSubject", "lib", "Cls", DetectorType.LOCK_LEAKS,
                Contract.THREAD_SAFE, RecordingSubject.Expectation.MUST_FIRE, "rat");
        assertDoesNotThrow(() ->
                CorpusGates.everyRecordingFindingIsAttributed(
                        List.of(finding("recSubject", someDetectorClass())), id -> id.equals("recSubject") ? row : null));
    }

    // --- Detection ---------------------------------------------------------------------------

    @Test
    @DisplayName("a silent unsafe group fails the detection floor")
    void aSilentGroupFailsTheDetectionFloor() {
        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.theUnsafeGroupIsDetected(List.of()));
    }

    @Test
    @DisplayName("a sweep by another detector still fails, because the two that must speak did not")
    void aSweepByAnotherDetectorStillFailsTheDetectionGate() {
        String other = DetectorExposure.classOf(
                aDetectorOutside(CorpusGates.exercisedAgentDetectors()));
        List<CorpusRecorder.Finding> everyUnsafeSubject = new ArrayList<>();
        for (Subject subject : Corpus.subjects()) {
            if (subject.contract() == Contract.NOT_THREAD_SAFE) {
                everyUnsafeSubject.add(finding(subject.testMethod(), other));
            }
        }

        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.theUnsafeGroupIsDetected(everyUnsafeSubject));
    }

    // --- The control lane --------------------------------------------------------------------

    @Test
    @DisplayName("an agent-fed detector speaking fails the control lane's silence gate")
    void anAgentFedDetectorSpeakingFailsTheControlGate() {
        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.theAgentFedSetIsSilentWithoutTheAgent(
                        List.of(finding(aSubjectWith(Contract.NOT_THREAD_SAFE).testMethod(),
                                DetectorExposure.classOf(anAgentFedDetector())))));
    }

    @Test
    @DisplayName("the attachment gate rejects a control lane in this fork, which has the agent on")
    void theAttachmentGateRejectsAnAttachedControlLane() {
        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.theAgentIsAttachedTheWayThisLaneRequires(CorpusLane.AGENT_OFF));
    }

    @Test
    @DisplayName("and accepts the attached lane it is running in")
    void theAttachmentGateAcceptsTheAttachedLane() {
        assertDoesNotThrow(
                () -> CorpusGates.theAgentIsAttachedTheWayThisLaneRequires(CorpusLane.AGENT_ON));
    }

    // --- Pair outcomes -----------------------------------------------------------------------

    @Test
    @DisplayName("a recording lane that reported nothing fails every MUST_FIRE row")
    void silenceEverywhereFailsTheOutcomeGate() {
        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.everySubjectGotTheOutcomeItsRecordedCallsOblige(
                        List.of(), CorpusLane.RECORDING));
    }

    @Test
    @DisplayName("a silent MUST_FIRE row's failure carries the evidence kept for it (#1133)")
    void aSilentFiringRowSaysWhatItSaw() {
        List<CorpusRecorder.Finding> findings = new ArrayList<>(everyFiringRowFiring());
        RecordingSubject firing = aFiringRow();
        findings.removeIf(f -> f.subject().equals(firing.testMethod()));
        CorpusRecorder.noteEvidence(firing.testMethod(), "crossWorkerTakes=7");
        try {
            AssertionFailedError failure = assertThrows(AssertionFailedError.class,
                    () -> CorpusGates.everySubjectGotTheOutcomeItsRecordedCallsOblige(
                            findings, CorpusLane.RECORDING));
            String line = failure.getMessage();
            assertTrue(line.contains("SILENT but must fire: " + firing.testMethod()), line);
            assertTrue(line.contains("publishedEvents=") && line.contains("crossWorkerTakes=7"),
                    "a silent row must say how many events it published and what it noted, or the"
                            + " next one-in-a-hundred failure is as unexplained as the last: " + line);
        } finally {
            CorpusRecorder.noteEvidence(firing.testMethod(), null);
        }
    }

    @Test
    @DisplayName("exactly the stated outcomes pass it")
    void theStatedOutcomesPassTheOutcomeGate() {
        assertDoesNotThrow(() -> CorpusGates.everySubjectGotTheOutcomeItsRecordedCallsOblige(
                everyFiringRowFiring(), CorpusLane.RECORDING));
    }

    @Test
    @DisplayName("one extra finding on a silent row's own detector fails it")
    void oneFindingOnASilentRowFailsTheOutcomeGate() {
        List<CorpusRecorder.Finding> findings = new ArrayList<>(everyFiringRowFiring());
        RecordingSubject silent = aSilentRow();
        findings.add(finding(silent.testMethod(), DetectorExposure.classOf(silent.detector())));

        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.everySubjectGotTheOutcomeItsRecordedCallsOblige(
                        findings, CorpusLane.RECORDING));
    }

    @Test
    @DisplayName("a finding with null severity fails the outcome gate: effective findings require severity")
    void aFindingWithNullSeverityFailsTheOutcomeGate() {
        List<CorpusRecorder.Finding> findings = new ArrayList<>(everyFiringRowFiring());
        RecordingSubject firing = aFiringRow();
        findings.removeIf(f -> f.subject().equals(firing.testMethod()));
        findings.add(new CorpusRecorder.Finding(firing.testMethod(),
                DetectorExposure.classOf(firing.detector()), null, TrustTier.PROMPT,
                "valid message", "evidence"));

        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.everySubjectGotTheOutcomeItsRecordedCallsOblige(
                        findings, CorpusLane.RECORDING));
    }

    @Test
    @DisplayName("a finding with a blank message fails the outcome gate: effective findings require a message")
    void aFindingWithBlankMessageFailsTheOutcomeGate() {
        List<CorpusRecorder.Finding> findings = new ArrayList<>(everyFiringRowFiring());
        RecordingSubject firing = aFiringRow();
        findings.removeIf(f -> f.subject().equals(firing.testMethod()));
        findings.add(new CorpusRecorder.Finding(firing.testMethod(),
                DetectorExposure.classOf(firing.detector()), IssueSeverity.HIGH, TrustTier.PROMPT,
                "   ", "evidence"));

        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.everySubjectGotTheOutcomeItsRecordedCallsOblige(
                        findings, CorpusLane.RECORDING));
    }

    @Test
    @DisplayName("a finding with null evidence fails the outcome gate: effective findings require evidence")
    void aFindingWithNullEvidenceFailsTheOutcomeGate() {
        List<CorpusRecorder.Finding> findings = new ArrayList<>(everyFiringRowFiring());
        RecordingSubject firing = aFiringRow();
        findings.removeIf(f -> f.subject().equals(firing.testMethod()));
        findings.add(new CorpusRecorder.Finding(firing.testMethod(),
                DetectorExposure.classOf(firing.detector()), IssueSeverity.HIGH, TrustTier.PROMPT,
                "valid message", null));

        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.everySubjectGotTheOutcomeItsRecordedCallsOblige(
                        findings, CorpusLane.RECORDING));
    }

    @Test
    @DisplayName("a finding with blank evidence fails the outcome gate: effective findings require evidence")
    void aFindingWithBlankEvidenceFailsTheOutcomeGate() {
        List<CorpusRecorder.Finding> findings = new ArrayList<>(everyFiringRowFiring());
        RecordingSubject firing = aFiringRow();
        findings.removeIf(f -> f.subject().equals(firing.testMethod()));
        findings.add(new CorpusRecorder.Finding(firing.testMethod(),
                DetectorExposure.classOf(firing.detector()), IssueSeverity.HIGH, TrustTier.PROMPT,
                "valid message", "   "));

        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.everySubjectGotTheOutcomeItsRecordedCallsOblige(
                        findings, CorpusLane.RECORDING));
    }

    @Test
    @DisplayName("a finding with mismatched expected severity fails the outcome gate")
    void aFindingWithMismatchedExpectedSeverityFailsTheOutcomeGate() {
        RecordingSubject firing = new RecordingSubject(
                "test_method", "JDK", "java.lang.Object",
                DetectorType.LOCK_ORDER, Contract.THREAD_SAFE,
                RecordingSubject.Expectation.MUST_FIRE,
                "locks ordered inconsistently",
                IssueSeverity.CRITICAL);
        List<CorpusRecorder.Finding> findings = List.of(
                new CorpusRecorder.Finding("test_method",
                        DetectorExposure.classOf(DetectorType.LOCK_ORDER),
                        IssueSeverity.LOW, TrustTier.PROMPT,
                        "lock order violation", "evidence"));

        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.everySubjectGotTheOutcomeItsRecordedCallsOblige(
                        findings, CorpusLane.RECORDING, List.of(firing)));
    }

    @Test
    @DisplayName("a firing row with no pinned severity fails the pinning gate (#660)")
    void aFiringRowWithNoPinnedSeverityFailsThePinningGate() {
        RecordingSubject unpinned = new RecordingSubject(
                "test_method", "JDK", "java.lang.Object",
                DetectorType.LOCK_ORDER, Contract.THREAD_SAFE,
                RecordingSubject.Expectation.MUST_FIRE,
                "locks ordered inconsistently");

        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.everyFiringRowPinsItsSeverity(List.of(unpinned)));
    }

    @Test
    @DisplayName("a pinned firing row and an unpinned silent row pass the pinning gate (#660)")
    void pinnedFiringRowsAndUnpinnedSilentRowsPassThePinningGate() {
        RecordingSubject pinned = new RecordingSubject(
                "fires", "JDK", "java.lang.Object",
                DetectorType.LOCK_ORDER, Contract.THREAD_SAFE,
                RecordingSubject.Expectation.MUST_FIRE,
                "locks ordered inconsistently",
                IssueSeverity.CRITICAL);
        RecordingSubject silent = new RecordingSubject(
                "stays_silent", "JDK", "java.lang.Object",
                DetectorType.LOCK_ORDER, Contract.THREAD_SAFE,
                RecordingSubject.Expectation.MUST_STAY_SILENT,
                "locks ordered consistently");

        assertDoesNotThrow(() -> CorpusGates.everyFiringRowPinsItsSeverity(List.of(pinned, silent)));
    }

    @Test
    @DisplayName("every real firing row in both pair lanes pins its severity (#660)")
    void everyRealFiringRowPinsItsSeverity() {
        assertDoesNotThrow(() -> CorpusGates.everyFiringRowPinsItsSeverity(CorpusLane.RECORDING));
        assertDoesNotThrow(() -> CorpusGates.everyFiringRowPinsItsSeverity(CorpusLane.AGENT_PAIRS));
    }

    @Test
    @DisplayName("a finding matching expected severity passes the outcome gate")
    void aFindingMatchingExpectedSeverityPassesTheOutcomeGate() {
        RecordingSubject firing = new RecordingSubject(
                "test_method", "JDK", "java.lang.Object",
                DetectorType.LOCK_ORDER, Contract.THREAD_SAFE,
                RecordingSubject.Expectation.MUST_FIRE,
                "locks ordered inconsistently",
                IssueSeverity.CRITICAL);
        List<CorpusRecorder.Finding> findings = List.of(
                new CorpusRecorder.Finding("test_method",
                        DetectorExposure.classOf(DetectorType.LOCK_ORDER),
                        IssueSeverity.CRITICAL, TrustTier.PROMPT,
                        "lock order violation", "evidence"));

        assertDoesNotThrow(() -> CorpusGates.everySubjectGotTheOutcomeItsRecordedCallsOblige(
                findings, CorpusLane.RECORDING, List.of(firing)));
    }

    @Test
    @DisplayName("a row pinned to one defect fails when its detector named only another field (#1707)")
    void aRowPinnedToADefectFailsWhenItsDetectorNamedAnotherField() {
        RecordingSubject row = new RecordingSubject(
                "pinned", "jgroups", "org.jgroups.protocols.pbcast.NAKACK2",
                DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                RecordingSubject.Expectation.MUST_FIRE, "a counter bumped without a lock",
                IssueSeverity.HIGH);
        java.util.Map<String, String> required = java.util.Map.of("pinned", "NAKACK2.num_messages_sent:");
        java.util.function.Function<String, List<CorpusRecorder.Finding>> reporting = evidence -> List.of(
                new CorpusRecorder.Finding("pinned",
                        DetectorExposure.classOf(DetectorType.ATOMICITY_VIOLATIONS),
                        IssueSeverity.HIGH, TrustTier.PROMPT, "atomicity", evidence));

        assertThrows(AssertionFailedError.class, () -> CorpusGates.everyNamedDefectIsNamed(
                reporting.apply("report=org.jgroups.Header.prot_id: mixed"), List.of(row), required));
        assertThrows(AssertionFailedError.class, () -> CorpusGates.everyNamedDefectIsNamed(
                List.of(), List.of(row), required));
        assertDoesNotThrow(() -> CorpusGates.everyNamedDefectIsNamed(
                reporting.apply("report=x.NAKACK2.num_messages_sent: mixed"), List.of(row), required));
    }

    // --- Collateral silence ------------------------------------------------------------------

    @Test
    @DisplayName("a VERDICT finding from another detector on a silent row fails the collateral gate")
    void aVerdictCollateralFindingOnASilentRowFails() {
        RecordingSubject silent = aSilentRow();
        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.noCollateralFindingOnASilentRow(
                        List.of(finding(silent.testMethod(),
                                DetectorExposure.classOf(aDetectorOtherThan(silent.detector())),
                                TrustTier.VERDICT, IssueSeverity.CRITICAL)),
                        CorpusLane.RECORDING));
    }

    @Test
    @DisplayName("a PROMPT finding on a recording-lane silent row fails: that lane's bar is absolute")
    void aPromptCollateralFindingOnARecordingSilentRowFails() {
        RecordingSubject silent = aSilentRow();
        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.noCollateralFindingOnASilentRow(
                        List.of(finding(silent.testMethod(),
                                DetectorExposure.classOf(aDetectorOtherThan(silent.detector())),
                                TrustTier.PROMPT, IssueSeverity.MEDIUM)),
                        CorpusLane.RECORDING));
    }

    @Test
    @DisplayName("so does a VERDICT finding at LOW severity, which the agent-pair bar would allow")
    void aLowSeverityVerdictCollateralFindingFailsInTheRecordingLane() {
        RecordingSubject silent = aSilentRow();
        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.noCollateralFindingOnASilentRow(
                        List.of(finding(silent.testMethod(),
                                DetectorExposure.classOf(aDetectorOtherThan(silent.detector())),
                                TrustTier.VERDICT, IssueSeverity.LOW)),
                        CorpusLane.RECORDING));
    }

    @Test
    @DisplayName("the same PROMPT finding passes in the agent-pair lane, where the bar is VERDICT")
    void aPromptCollateralFindingInTheAgentPairLanePasses() {
        RecordingSubject silent = aSilentRow(CorpusLane.AGENT_PAIRS);
        assertDoesNotThrow(() -> CorpusGates.noCollateralFindingOnASilentRow(
                List.of(finding(silent.testMethod(),
                        DetectorExposure.classOf(aDetectorOtherThan(silent.detector())),
                        TrustTier.PROMPT, IssueSeverity.MEDIUM)),
                CorpusLane.AGENT_PAIRS));
    }

    @Test
    @DisplayName("and so does a VERDICT finding at MEDIUM, which is the one entry that lane prints")
    void aMediumSeverityVerdictCollateralFindingInTheAgentPairLanePasses() {
        RecordingSubject silent = aSilentRow(CorpusLane.AGENT_PAIRS);
        assertDoesNotThrow(() -> CorpusGates.noCollateralFindingOnASilentRow(
                List.of(finding(silent.testMethod(),
                        DetectorExposure.classOf(aDetectorOtherThan(silent.detector())),
                        TrustTier.VERDICT, IssueSeverity.MEDIUM)),
                CorpusLane.AGENT_PAIRS));
    }

    /**
     * The agent-pair bar reads the tier the runner gated on, as the idiom lane does since #837. A
     * graded detector's violation carries its detector's row tier, the weakest grade it can
     * produce, so a verdict-grade finding from a PROMPT-rated detector passed this bar as a prompt
     * (#843).
     */
    @Test
    @DisplayName("a graded VERDICT finding from a PROMPT-rated detector fails the agent-pair bar")
    void aGradedVerdictCollateralFindingInTheAgentPairLaneFails() {
        RecordingSubject silent = aSilentRow(CorpusLane.AGENT_PAIRS);
        DetectorType graded = DetectorType.LOCK_LEAKS;
        assertTrue(silent.detector() != graded && PairEvidence.carriesPerFindingGrades(graded),
                "precondition: the collateral detector grades its findings and is not the row's own");
        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.noCollateralFindingOnASilentRow(
                        List.of(new CorpusRecorder.Finding(silent.testMethod(), DetectorExposure.classOf(graded),
                                IssueSeverity.CRITICAL, TrustTier.PROMPT, "leak the lock confirmed", "-",
                                TrustTier.VERDICT)),
                        CorpusLane.AGENT_PAIRS));
    }

    @Test
    @DisplayName("a VERDICT finding on a firing row passes, since a second true positive is not noise")
    void aCollateralFindingOnAFiringRowPasses() {
        RecordingSubject firing = aFiringRow();
        assertDoesNotThrow(() -> CorpusGates.noCollateralFindingOnASilentRow(
                List.of(finding(firing.testMethod(),
                        DetectorExposure.classOf(aDetectorOtherThan(firing.detector())),
                        TrustTier.VERDICT, IssueSeverity.CRITICAL)),
                CorpusLane.RECORDING));
    }

    @Test
    @DisplayName("the stated outcomes carry no collateral, so the gate is not firing on the lane")
    void theStatedOutcomesCarryNoCollateral() {
        assertDoesNotThrow(() -> CorpusGates.noCollateralFindingOnASilentRow(
                everyFiringRowFiring(), CorpusLane.RECORDING));
    }

    // --- The 5 previously unexercised gates ----------------------------------------------------

    static class DummySubjectSuite {
        @se.deversity.asynctest.AsyncTest(detectAll = true)
        void subjectA() {}

        @se.deversity.asynctest.AsyncTest(detectAll = true)
        void subjectB() {}
    }

    @Test
    @DisplayName("a missing test method fails the subject exercise gate")
    void missingAsyncTestMethodFailsSubjectExerciseGate() {
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.everySubjectIsExercised(DummySubjectSuite.class, Set.of("subjectA", "subjectB", "subjectC")));
    }

    @Test
    @DisplayName("an unregistered test method fails the subject exercise gate")
    void unregisteredAsyncTestMethodFailsSubjectExerciseGate() {
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.everySubjectIsExercised(DummySubjectSuite.class, Set.of("subjectA")));
    }

    @Test
    @DisplayName("matching subjects pass the subject exercise gate")
    void matchingSubjectsPassSubjectExerciseGate() {
        assertDoesNotThrow(() ->
                CorpusGates.everySubjectIsExercised(DummySubjectSuite.class, Set.of("subjectA", "subjectB")));
    }

    @Test
    @DisplayName("a missing test method fails the recording subject exercise gate")
    void missingRecordingAsyncTestMethodFailsSubjectExerciseGate() {
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.everyRecordingSubjectIsExercised(DummySubjectSuite.class,
                        Set.of("subjectA", "subjectB", "subjectC")));
    }

    @Test
    @DisplayName("an unregistered test method fails the recording subject exercise gate")
    void unregisteredRecordingAsyncTestMethodFailsSubjectExerciseGate() {
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.everyRecordingSubjectIsExercised(DummySubjectSuite.class, Set.of("subjectA")));
    }

    @Test
    @DisplayName("matching subjects pass the recording subject exercise gate")
    void matchingRecordingSubjectsPassSubjectExerciseGate() {
        assertDoesNotThrow(() ->
                CorpusGates.everyRecordingSubjectIsExercised(DummySubjectSuite.class,
                        Set.of("subjectA", "subjectB")));
    }

    @Test
    @DisplayName("an unexposed paired detector fails the paired exposure gate")
    void unexposedPairedDetectorFailsPairedExposureGate() {
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.everyPairedDetectorIsExposed(CorpusLane.RECORDING, Set.of(unexposedIn(CorpusLane.RECORDING))));
    }

    @Test
    @DisplayName("exposed paired detectors pass the paired exposure gate")
    void exposedPairedDetectorsPassPairedExposureGate() {
        assertDoesNotThrow(() ->
                CorpusGates.everyPairedDetectorIsExposed(CorpusLane.RECORDING, Corpus.pairedDetectors(CorpusLane.RECORDING)));
    }

    @Test
    @DisplayName("empty verdict evidence fails the verdict resolution gate")
    void emptyVerdictEvidenceFailsGate() {
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.everyCorpusBackedVerdictResolvesToItsPair("", id -> null));
    }

    @Test
    @DisplayName("malformed verdict evidence line fails the verdict resolution gate")
    void malformedVerdictEvidenceLineFailsGate() {
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.everyCorpusBackedVerdictResolvesToItsPair("LOCK_LEAKS_NO_EQUALS", id -> null));
    }

    @Test
    @DisplayName("unpaired verdict evidence line fails the verdict resolution gate")
    void unpairedVerdictEvidenceLineFailsGate() {
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.everyCorpusBackedVerdictResolvesToItsPair("LOCK_LEAKS=onlyOneSubject", id -> null));
    }

    @Test
    @DisplayName("missing subject in verdict evidence fails the verdict resolution gate")
    void missingSubjectInVerdictEvidenceFailsGate() {
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.everyCorpusBackedVerdictResolvesToItsPair("LOCK_LEAKS=subFire,subSilent", id -> null));
    }

    @Test
    @DisplayName("wrong detector in verdict evidence fails the verdict resolution gate")
    void wrongDetectorInVerdictEvidenceFailsGate() {
        RecordingSubject fire = new RecordingSubject("subFire", "lib", "Cls", DetectorType.DEADLOCKS,
                Contract.THREAD_SAFE, RecordingSubject.Expectation.MUST_FIRE, "rat");
        RecordingSubject silent = new RecordingSubject("subSilent", "lib", "Cls", DetectorType.DEADLOCKS,
                Contract.THREAD_SAFE, RecordingSubject.Expectation.MUST_STAY_SILENT, "rat");
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.everyCorpusBackedVerdictResolvesToItsPair("LOCK_LEAKS=subFire,subSilent",
                        id -> id.equals("subFire") ? fire : silent));
    }

    @Test
    @DisplayName("wrong expectation in verdict evidence fails the verdict resolution gate")
    void wrongExpectationInVerdictEvidenceFailsGate() {
        RecordingSubject wrongFire = new RecordingSubject("subSilent", "lib", "Cls", DetectorType.LOCK_LEAKS,
                Contract.THREAD_SAFE, RecordingSubject.Expectation.MUST_STAY_SILENT, "rat");
        RecordingSubject rightSilent = new RecordingSubject("subSilent2", "lib", "Cls", DetectorType.LOCK_LEAKS,
                Contract.THREAD_SAFE, RecordingSubject.Expectation.MUST_STAY_SILENT, "rat");
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.everyCorpusBackedVerdictResolvesToItsPair("LOCK_LEAKS=subSilent,subSilent2",
                        id -> id.equals("subSilent") ? wrongFire : rightSilent));
    }

    @Test
    @DisplayName("valid verdict evidence passes the verdict resolution gate")
    void validVerdictEvidencePassesGate() {
        RecordingSubject fire = new RecordingSubject("subFire", "lib", "Cls", DetectorType.LOCK_LEAKS,
                Contract.THREAD_SAFE, RecordingSubject.Expectation.MUST_FIRE, "rat");
        RecordingSubject silent = new RecordingSubject("subSilent", "lib", "Cls", DetectorType.LOCK_LEAKS,
                Contract.THREAD_SAFE, RecordingSubject.Expectation.MUST_STAY_SILENT, "rat");
        assertDoesNotThrow(() ->
                CorpusGates.everyCorpusBackedVerdictResolvesToItsPair("LOCK_LEAKS=subFire,subSilent",
                        id -> id.equals("subFire") ? fire : silent));
    }

    @Test
    @DisplayName("the idiom lane's lock pair resolves as verdict evidence")
    void idiomLanePairResolvesAsVerdictEvidence() {
        // The pair CONCURRENT_MAP_CHECK_THEN_ACT's VERDICT rested on from its lockset (#828) until
        // its report graded each finding (#1249): the same containsKey-then-put with and without
        // the map's monitor. The line still resolves; it is kept, commented, in the evidence file.
        assertDoesNotThrow(() -> CorpusGates.everyCorpusBackedVerdictResolvesToItsPair(
                "CONCURRENT_MAP_CHECK_THEN_ACT = idiom_synchronizedCheckThenAct_withoutTheMonitor, "
                        + "idiom_synchronizedCheckThenAct_onAConcurrentHashMap",
                Corpus::recordingByTestMethod));
    }

    @Test
    @DisplayName("a known gap cited as the silent half fails the verdict resolution gate")
    void knownGapCitedAsSilentHalfFailsGate() {
        // A known gap is a correct idiom its detector still reports on, so it is no silent half.
        AssertionFailedError failure = assertThrows(AssertionFailedError.class, () ->
                CorpusGates.everyCorpusBackedVerdictResolvesToItsPair(
                        "SHARED_MESSAGE_DIGEST = idiom_digestHolderPool_peekedByEveryThread, "
                                + "idiom_digestHolderPool_checkedOutUnderALock",
                        Corpus::recordingByTestMethod,
                        Map.of("idiom_digestHolderPool_checkedOutUnderALock", "a gap for this test")));
        assertTrue(failure.getMessage().contains("idiom_digestHolderPool_checkedOutUnderALock is a known gap"),
                failure.getMessage());
    }

    @Test
    @DisplayName("a silent half that expects a note fails the verdict resolution gate")
    void silentHalfExpectingANoteFailsGate() {
        RecordingSubject fire = new RecordingSubject("subFire", "lib", "Cls", DetectorType.LOCK_LEAKS,
                Contract.THREAD_SAFE, RecordingSubject.Expectation.MUST_FIRE, "rat");
        RecordingSubject note = new RecordingSubject("subNote", "lib", "Cls", DetectorType.LOCK_LEAKS,
                Contract.THREAD_SAFE, RecordingSubject.Expectation.MUST_STAY_SILENT, "rat",
                IssueSeverity.LOW);
        AssertionFailedError failure = assertThrows(AssertionFailedError.class, () ->
                CorpusGates.everyCorpusBackedVerdictResolvesToItsPair("LOCK_LEAKS=subFire,subNote",
                        id -> id.equals("subFire") ? fire : note));
        assertTrue(failure.getMessage().contains("subNote expects a LOW note"), failure.getMessage());
    }

    @Test
    @DisplayName("a pair whose halves come from two lanes fails the verdict resolution gate")
    void mixedLanePairFailsGate() {
        // Each half is valid on its own: the recording lane's firing check-then-act and the idiom
        // lane's silent one. Their bodies and feeds differ, so the pair separates on more than the
        // defect (#842).
        AssertionFailedError failure = assertThrows(AssertionFailedError.class, () ->
                CorpusGates.everyCorpusBackedVerdictResolvesToItsPair(
                        "CONCURRENT_MAP_CHECK_THEN_ACT = recorded_concurrentReferenceHashMap_checkThenAct, "
                                + "idiom_synchronizedCheckThenAct_onAConcurrentHashMap",
                        Corpus::recordingByTestMethod));
        assertTrue(failure.getMessage().contains("recorded_concurrentReferenceHashMap_checkThenAct comes from "
                + "the recording lane and idiom_synchronizedCheckThenAct_onAConcurrentHashMap from the "
                + "idioms lane"), failure.getMessage());
    }

    @Test
    @DisplayName("every line of the shipped verdict evidence passes the verdict resolution gate")
    void shippedVerdictEvidencePassesGate() {
        // The recording lane runs this gate too; here it also runs in the agent-on fork, so a
        // line that breaks it fails without waiting for a lane run.
        assertDoesNotThrow(() -> CorpusGates.everyCorpusBackedVerdictResolvesToItsPair());
    }

    @Test
    @DisplayName("silent row never calling detector fails the silent row premise gate")
    void silentRowNeverCallingDetectorFailsGate() {
        String fakeSource = "void rowQuiet() { int x = 1; }";
        RecordingSubject silent = new RecordingSubject("rowQuiet", "lib", "Cls", DetectorType.LOCK_LEAKS,
                Contract.THREAD_SAFE, RecordingSubject.Expectation.MUST_STAY_SILENT, "rat");
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.everySilentRowReachesItsDetector(fakeSource, List.of(silent)));
    }

    @Test
    @DisplayName("silent row calling its detector passes the silent row premise gate")
    void silentRowCallingDetectorPassesGate() {
        String fakeSource = "void rowQuiet() { AsyncTestContext.lockLeakDetector(); }";
        RecordingSubject silent = new RecordingSubject("rowQuiet", "lib", "Cls", DetectorType.LOCK_LEAKS,
                Contract.THREAD_SAFE, RecordingSubject.Expectation.MUST_STAY_SILENT, "rat");
        assertDoesNotThrow(() ->
                CorpusGates.everySilentRowReachesItsDetector(fakeSource, List.of(silent)));
    }

    @Test
    @DisplayName("agent row touching recording API fails the agent row premise gate")
    void agentRowTouchingRecordingApiFailsGate() {
        String fakeSource = "void loud() { AsyncTestContext.sharedInstanceMonitor(); }";
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.noAgentRowRecordedItsOwnFinding(fakeSource, List.of()));
    }

    @Test
    @DisplayName("agent pair dropping a call in the silent row fails the premise gate")
    void agentPairDroppingCallInSilentRowFailsGate() {
        String fakeSource = """
                void loud() { obj.methodA(); obj.methodB(); }
                void quiet() { obj.methodA(); }
                """;
        RecordingSubject loud = new RecordingSubject("loud", "lib", "Cls", DetectorType.SIMPLE_DATE_FORMAT,
                Contract.NOT_THREAD_SAFE, RecordingSubject.Expectation.MUST_FIRE, "rat");
        RecordingSubject quiet = new RecordingSubject("quiet", "lib", "Cls", DetectorType.SIMPLE_DATE_FORMAT,
                Contract.NOT_THREAD_SAFE, RecordingSubject.Expectation.MUST_STAY_SILENT, "rat");
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.noAgentRowRecordedItsOwnFinding(fakeSource, List.of(loud, quiet)));
    }

    @Test
    @DisplayName("clean agent pair passes the premise gate")
    void cleanAgentPairPassesGate() {
        String fakeSource = """
                void loud() { obj.format(); }
                void quiet() { obj.format(); }
                """;
        RecordingSubject loud = new RecordingSubject("loud", "lib", "Cls", DetectorType.SIMPLE_DATE_FORMAT,
                Contract.NOT_THREAD_SAFE, RecordingSubject.Expectation.MUST_FIRE, "rat");
        RecordingSubject quiet = new RecordingSubject("quiet", "lib", "Cls", DetectorType.SIMPLE_DATE_FORMAT,
                Contract.NOT_THREAD_SAFE, RecordingSubject.Expectation.MUST_STAY_SILENT, "rat");
        assertDoesNotThrow(() ->
                CorpusGates.noAgentRowRecordedItsOwnFinding(fakeSource, List.of(loud, quiet)));
    }

    // --- Library exclusion lane gate ---------------------------------------------------------

    @Test
    @DisplayName("empty library rows fails the library exclusion gate")
    void emptyLibraryRowsFailsLibraryExclusionGate() {
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.checkLibraryExclusionLane(
                        List.of(), Set.of(), 50, List.of(), List.of("com.google.common."), 0));
    }

    @Test
    @DisplayName("missing async test method fails the library exclusion gate")
    void missingAsyncTestMethodFailsLibraryExclusionGate() {
        RecordingSubject row = new RecordingSubject(
                "guavaSubject", "com.google.guava:guava", "com.google.common.cache.LocalCache",
                DetectorType.LOCK_LEAKS, Contract.THREAD_SAFE, RecordingSubject.Expectation.MUST_FIRE, "rat");
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.checkLibraryExclusionLane(
                        List.of(), Set.of("otherMethod"), 50, List.of(row), List.of("com.google.common."), 50));
    }

    @Test
    @DisplayName("uncovered library package fails the library exclusion gate")
    void uncoveredLibraryPackageFailsLibraryExclusionGate() {
        RecordingSubject row = new RecordingSubject(
                "guavaSubject", "com.google.guava:guava", "com.google.common.cache.LocalCache",
                DetectorType.LOCK_LEAKS, Contract.THREAD_SAFE, RecordingSubject.Expectation.MUST_FIRE, "rat");
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.checkLibraryExclusionLane(
                        List.of(), Set.of("guavaSubject"), 50, List.of(row), List.of("org.apache.commons."), 50));
    }

    @Test
    @DisplayName("execution count mismatch fails the library exclusion gate")
    void executionCountMismatchFailsLibraryExclusionGate() {
        RecordingSubject row = new RecordingSubject(
                "guavaSubject", "com.google.guava:guava", "com.google.common.cache.LocalCache",
                DetectorType.LOCK_LEAKS, Contract.THREAD_SAFE, RecordingSubject.Expectation.MUST_FIRE, "rat");
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.checkLibraryExclusionLane(
                        List.of(), Set.of("guavaSubject"), 50, List.of(row), List.of("com.google.common."), 49));
    }

    @Test
    @DisplayName("still firing library row fails the library exclusion gate")
    void stillFiringLibraryRowFailsLibraryExclusionGate() {
        RecordingSubject row = new RecordingSubject(
                "guavaSubject", "com.google.guava:guava", "com.google.common.cache.LocalCache",
                DetectorType.LOCK_LEAKS, Contract.THREAD_SAFE, RecordingSubject.Expectation.MUST_FIRE, "rat");
        CorpusRecorder.Finding finding = finding("guavaSubject", DetectorExposure.classOf(DetectorType.LOCK_LEAKS));
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.checkLibraryExclusionLane(
                        List.of(finding), Set.of("guavaSubject"), 50, List.of(row), List.of("com.google.common."), 50));
    }

    @Test
    @DisplayName("clean excluded library rows pass the library exclusion gate")
    void cleanExcludedLibraryRowsPassLibraryExclusionGate() {
        RecordingSubject row = new RecordingSubject(
                "guavaSubject", "com.google.guava:guava", "com.google.common.cache.LocalCache",
                DetectorType.LOCK_LEAKS, Contract.THREAD_SAFE, RecordingSubject.Expectation.MUST_FIRE, "rat");
        assertDoesNotThrow(() ->
                CorpusGates.checkLibraryExclusionLane(
                        List.of(), Set.of("guavaSubject"), 50, List.of(row), List.of("com.google.common."), 50));
    }

    // --- Lane Premises -----------------------------------------------------------------------

    @Test
    @DisplayName("a silent deadlock row running after deadlock started fails the deadlock order premise")
    void silentDeadlockRowOnDirtyJvmFailsPremise() {
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.theDeadlockRowsRanInOrder(false, true));
    }

    @Test
    @DisplayName("a silent deadlock row running on a clean JVM passes the deadlock order premise")
    void silentDeadlockRowOnCleanJvmPassesPremise() {
        assertDoesNotThrow(() ->
                CorpusGates.theDeadlockRowsRanInOrder(true, false));
    }

    @Test
    @DisplayName("more than one physical connection fails the pooled rows premise")
    void multipleConnectionsFailPooledRowsPremise() {
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.thePooledRowsPremiseHeld(2, 6));
    }

    @Test
    @DisplayName("zero physical connections fail the pooled rows premise")
    void zeroConnectionsFailPooledRowsPremise() {
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.thePooledRowsPremiseHeld(0, 6));
    }

    @Test
    @DisplayName("a single thread using the pool fails the pooled rows premise")
    void singleThreadFailsPooledRowsPremise() {
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.thePooledRowsPremiseHeld(1, 1));
    }

    @Test
    @DisplayName("one connection reaching multiple threads passes the pooled rows premise")
    void singleConnectionMultipleThreadsPassesPooledRowsPremise() {
        assertDoesNotThrow(() ->
                CorpusGates.thePooledRowsPremiseHeld(1, 6));
    }

    @Test
    @DisplayName("an unexpected notify outcome fails the illegal notify premise")
    void unexpectedNotifyOutcomeFailsIllegalNotifyPremise() {
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.theIllegalNotifyReallyThrew("NullPointerException"));
        assertThrows(AssertionFailedError.class, () ->
                CorpusGates.theIllegalNotifyReallyThrew(null));
    }

    @Test
    @DisplayName("IllegalMonitorStateException passes the illegal notify premise")
    void illegalMonitorStateExceptionPassesIllegalNotifyPremise() {
        assertDoesNotThrow(() ->
                CorpusGates.theIllegalNotifyReallyThrew("IllegalMonitorStateException"));
    }

    // --- The idiom lane ------------------------------------------------------------------------

    @Test
    @DisplayName("a FACT finding from any detector on a correct idiom fails the idiom gate")
    void aFactFindingOnACorrectIdiomFails() {
        RecordingSubject correct = anIdiom(RecordingSubject.Expectation.MUST_STAY_SILENT, null);
        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.everyCorrectIdiomDrewNothingWorthFailingOn(
                        List.of(finding(correct.testMethod(),
                                DetectorExposure.classOf(aDetectorOtherThan(correct.detector())),
                                TrustTier.FACT, IssueSeverity.LOW)),
                        List.of(correct), java.util.Map.of()));
    }

    @Test
    @DisplayName("a PROMPT finding from another detector on a correct idiom passes: it is printed")
    void aPromptFindingFromAnotherDetectorOnACorrectIdiomPasses() {
        RecordingSubject correct = anIdiom(RecordingSubject.Expectation.MUST_STAY_SILENT, null);
        assertDoesNotThrow(() -> CorpusGates.everyCorrectIdiomDrewNothingWorthFailingOn(
                List.of(finding(correct.testMethod(),
                        DetectorExposure.classOf(aDetectorOtherThan(correct.detector())),
                        TrustTier.PROMPT, IssueSeverity.HIGH)),
                List.of(correct), java.util.Map.of()));
    }

    @Test
    @DisplayName("but a PROMPT finding from the detector a correct idiom names fails it")
    void aPromptFindingFromTheNamedDetectorOnACorrectIdiomFails() {
        RecordingSubject correct = anIdiom(RecordingSubject.Expectation.MUST_STAY_SILENT, null);
        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.everyCorrectIdiomDrewNothingWorthFailingOn(
                        List.of(finding(correct.testMethod(),
                                DetectorExposure.classOf(correct.detector()),
                                TrustTier.PROMPT, IssueSeverity.MEDIUM)),
                        List.of(correct), java.util.Map.of()));
    }

    @Test
    @DisplayName("a correct idiom expecting a note fails when the note is missing or moves")
    void aCorrectIdiomExpectingANoteFailsWithoutIt() {
        RecordingSubject noted = anIdiom(RecordingSubject.Expectation.MUST_STAY_SILENT,
                IssueSeverity.LOW);
        String own = DetectorExposure.classOf(noted.detector());
        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.everyCorrectIdiomDrewNothingWorthFailingOn(
                        List.of(), List.of(noted), java.util.Map.of()));
        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.everyCorrectIdiomDrewNothingWorthFailingOn(
                        List.of(finding(noted.testMethod(), own, TrustTier.ADVISORY,
                                IssueSeverity.MEDIUM)),
                        List.of(noted), java.util.Map.of()));
        assertDoesNotThrow(() -> CorpusGates.everyCorrectIdiomDrewNothingWorthFailingOn(
                List.of(finding(noted.testMethod(), own, TrustTier.ADVISORY, IssueSeverity.LOW)),
                List.of(noted), java.util.Map.of()));
    }

    @Test
    @DisplayName("a known gap passes while its detector reports, and fails the day it goes silent")
    void aKnownGapIsHeldInBothDirections() {
        RecordingSubject gap = anIdiom(RecordingSubject.Expectation.MUST_STAY_SILENT, null);
        java.util.Map<String, String> gaps = java.util.Map.of(gap.testMethod(), "synthetic");
        assertDoesNotThrow(() -> CorpusGates.everyCorrectIdiomDrewNothingWorthFailingOn(
                List.of(finding(gap.testMethod(), DetectorExposure.classOf(gap.detector()),
                        TrustTier.PROMPT, IssueSeverity.MEDIUM)),
                List.of(gap), gaps));
        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.everyCorrectIdiomDrewNothingWorthFailingOn(
                        List.of(), List.of(gap), gaps));
    }

    @Test
    @DisplayName("a known gap that names no correct row fails the idiom gate")
    void aKnownGapNamingNoRowFails() {
        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.everyCorrectIdiomDrewNothingWorthFailingOn(
                        List.of(), List.of(), java.util.Map.of("idiom_noSuchRow", "synthetic")));
    }

    @Test
    @DisplayName("a broken twin that woke nothing fails the idiom gate, and one that fired passes")
    void aSilentBrokenTwinFailsTheIdiomGate() {
        RecordingSubject twin = anIdiom(RecordingSubject.Expectation.MUST_FIRE, IssueSeverity.MEDIUM);
        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.everyBrokenTwinWokeItsDetector(
                        List.of(), CorpusLane.IDIOMS, List.of(twin)));
        assertDoesNotThrow(() -> CorpusGates.everyBrokenTwinWokeItsDetector(
                List.of(finding(twin.testMethod(), DetectorExposure.classOf(twin.detector()),
                        TrustTier.PROMPT, IssueSeverity.MEDIUM)),
                CorpusLane.IDIOMS, List.of(twin)));
    }

    @Test
    @DisplayName("a correct idiom without a broken twin after it fails the pairing gate")
    void aCorrectIdiomWithoutATwinFails() {
        RecordingSubject correct = anIdiom(RecordingSubject.Expectation.MUST_STAY_SILENT, null);
        RecordingSubject twin = anIdiom(RecordingSubject.Expectation.MUST_FIRE, IssueSeverity.MEDIUM);
        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.everyCorrectIdiomHasABrokenTwin(List.of(correct)));
        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.everyCorrectIdiomHasABrokenTwin(List.of(twin, correct)));
        assertDoesNotThrow(() -> CorpusGates.everyCorrectIdiomHasABrokenTwin(List.of(correct, twin)));
    }

    @Test
    @DisplayName("a graded detector's finding that arrives without grades is read at its evidence cap")
    void aGradedFindingIsReadAtItsCap() {
        List<String> misread = new ArrayList<>();
        for (DetectorType type : DetectorType.values()) {
            if (!PairEvidence.carriesPerFindingGrades(type)) {
                continue;
            }
            String name = DetectorExposure.classOf(type);
            TrustTier read = CorpusGates.claimedTier(
                    finding("idiom_any", name, TrustTier.ADVISORY, IssueSeverity.LOW));
            if (read != se.deversity.asynctest.diagnostics.DetectorTrust.capOfDetector(name)) {
                misread.add(name + " read as " + read);
            }
        }
        assertTrue(misread.isEmpty(), "graded findings not read at their cap: " + misread);
        assertTrue(CorpusGates.claimedTier(finding("idiom_any",
                        DetectorExposure.classOf(DetectorType.ATOMICITY_VIOLATIONS),
                        TrustTier.PROMPT, IssueSeverity.HIGH)) == TrustTier.PROMPT,
                "an ungraded detector's finding keeps its row tier");
    }

    /**
     * The runner hands a listener each graded finding's clamped tier (#837), so the idiom bar reads
     * what the gate read. Before, a graded detector's structural note on a correct idiom was read
     * at the detector's cap, VERDICT for an OBSERVED detector, and failed the lane as if it were
     * the observed mutation beside it.
     */
    @Test
    @DisplayName("a graded finding that carries its grades is read at its strongest grade, not the cap")
    void aGradedFindingIsReadAtItsStrongestGrade() {
        String graded = DetectorExposure.classOf(DetectorType.RECORD_MUTABLE_COMPONENT_LEAK);
        assertTrue(PairEvidence.carriesPerFindingGrades(DetectorType.RECORD_MUTABLE_COMPONENT_LEAK),
                "precondition: the subject grades its findings");
        CorpusRecorder.Finding note = new CorpusRecorder.Finding("idiom_any", graded, IssueSeverity.MEDIUM,
                TrustTier.PROMPT, "structural note", "-", TrustTier.PROMPT);
        CorpusRecorder.Finding mutation = new CorpusRecorder.Finding("idiom_any", graded, IssueSeverity.HIGH,
                TrustTier.PROMPT, "observed mutation", "-", TrustTier.VERDICT);

        org.junit.jupiter.api.Assertions.assertEquals(TrustTier.PROMPT, CorpusGates.claimedTier(note),
                "a report whose only grade is PROMPT claims PROMPT, whatever the detector's cap");
        org.junit.jupiter.api.Assertions.assertEquals(TrustTier.VERDICT, CorpusGates.claimedTier(mutation));
    }

    @Test
    @DisplayName("the recorder reads the strongest of the tiers a violation's findings carry")
    void theRecorderReadsTheStrongestFindingTier() {
        org.junit.jupiter.api.Assertions.assertEquals(TrustTier.VERDICT,
                CorpusRecorder.strongestFindingTier(java.util.Map.of("findingTiers", "PROMPT,VERDICT,FACT")));
        org.junit.jupiter.api.Assertions.assertEquals(TrustTier.ADVISORY,
                CorpusRecorder.strongestFindingTier(java.util.Map.of("findingTiers", "ADVISORY")));
        org.junit.jupiter.api.Assertions.assertNull(
                CorpusRecorder.strongestFindingTier(java.util.Map.of("trustTier", "PROMPT")),
                "an ungraded report carries no finding tiers, and the recorder must not invent one");
    }

    @Test
    @DisplayName("a body that records outside the named manual-API rows fails the idiom premise")
    void aBodyThatRecordsWithoutAReasonFails() {
        String source = "    void idiom_a() {\n"
                + "        AsyncTestContext.sharedRandomDetector();\n"
                + "    }\n";
        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.everyIdiomBodyRecordsOnlyWithAReason(source, java.util.Map.of()));
        assertDoesNotThrow(() -> CorpusGates.everyIdiomBodyRecordsOnlyWithAReason(
                source, java.util.Map.of("idiom_a", "synthetic")));
    }

    @Test
    @DisplayName("a named manual-API row whose body records nothing fails the idiom premise")
    void aManualApiRowThatRecordsNothingFails() {
        String source = "    void idiom_a() {\n"
                + "        use(1);\n"
                + "    }\n";
        assertThrows(AssertionFailedError.class,
                () -> CorpusGates.everyIdiomBodyRecordsOnlyWithAReason(
                        source, java.util.Map.of("idiom_a", "synthetic")));
    }

    // --- Fixtures ----------------------------------------------------------------------------

    /** {@return every MUST_FIRE row of the recording lane, reporting from its own detector} */
    private static List<CorpusRecorder.Finding> everyFiringRowFiring() {
        List<CorpusRecorder.Finding> findings = new ArrayList<>();
        for (RecordingSubject subject : Corpus.subjectsFor(CorpusLane.RECORDING)) {
            if (subject.expectation() == RecordingSubject.Expectation.MUST_FIRE) {
                findings.add(finding(subject.testMethod(),
                        DetectorExposure.classOf(subject.detector()), TrustTier.PROMPT,
                        subject.expectedSeverity() != null ? subject.expectedSeverity() : IssueSeverity.HIGH));
            }
        }
        return findings;
    }

    private static CorpusRecorder.Finding finding(String subject, String detectorClass) {
        return finding(subject, detectorClass, TrustTier.PROMPT, IssueSeverity.HIGH);
    }

    private static CorpusRecorder.Finding finding(String subject,
                                                  String detectorClass,
                                                  TrustTier tier,
                                                  IssueSeverity severity) {
        return new CorpusRecorder.Finding(subject, detectorClass, severity, tier,
                "synthetic finding built by CorpusGatesTest", "no evidence; nothing ran");
    }

    private static Subject aSubjectWith(Contract contract) {
        return Corpus.subjects().stream()
                .filter(subject -> subject.contract() == contract)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "the corpus holds no " + contract + " subject, so this gate cannot be "
                                + "shown to discriminate on the contract"));
    }

    private static RecordingSubject aSilentRow() {
        return aSilentRow(CorpusLane.RECORDING);
    }

    /**
     * {@return a {@code MUST_STAY_SILENT} row of {@code lane}}
     *
     * <p>The lane is a parameter because the collateral bar now differs by lane, so a test of the
     * agent-pair bar has to hand the gate a row that lane actually holds. Passing a recording-lane
     * row with {@code AGENT_PAIRS} would exercise nothing: {@code collateralOnSilentRows} walks
     * the lane's own subjects, so the finding would match no row and every bar would pass it.
     *
     * @param lane the lane whose rows the caller is testing
     */
    private static RecordingSubject aSilentRow(CorpusLane lane) {
        return aRowExpecting(lane, RecordingSubject.Expectation.MUST_STAY_SILENT);
    }

    private static RecordingSubject aFiringRow() {
        return aRowExpecting(CorpusLane.RECORDING, RecordingSubject.Expectation.MUST_FIRE);
    }

    private static RecordingSubject aRowExpecting(CorpusLane lane,
                                                  RecordingSubject.Expectation expectation) {
        return Corpus.subjectsFor(lane).stream()
                .filter(subject -> subject.expectation() == expectation)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "the " + lane.propertyValue() + " lane has no " + expectation + " row"));
    }

    /**
     * {@return a synthetic idiom row, so the idiom gates are shown to fail without a run}
     *
     * <p>Synthetic rather than drawn from the lane, because the gate's rules differ by what a row
     * pins, and the lane need not hold every combination.
     *
     * @param expectation      the row's expectation
     * @param expectedSeverity the severity it pins, or {@code null}
     */
    private static RecordingSubject anIdiom(RecordingSubject.Expectation expectation,
                                            IssueSeverity expectedSeverity) {
        return new RecordingSubject(
                "idiom_synthetic_" + expectation + "_" + expectedSeverity, "jdk:synthetic",
                "java.lang.Object", DetectorType.ATOMICITY_VIOLATIONS, Contract.THREAD_SAFE,
                expectation, "synthetic row built by CorpusGatesTest", expectedSeverity);
    }

    /** {@return any detector the trust table knows, where which one is beside the point} */
    private static String someDetectorClass() {
        return DetectorExposure.classOf(DetectorType.values()[0]);
    }

    private static DetectorType aDetectorOtherThan(DetectorType type) {
        for (DetectorType candidate : DetectorType.values()) {
            if (candidate != type) {
                return candidate;
            }
        }
        throw new IllegalStateException("the library ships one detector, so nothing is collateral");
    }

    private static DetectorType aDetectorOutside(Set<DetectorType> excluded) {
        for (DetectorType candidate : DetectorType.values()) {
            if (!excluded.contains(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("every detector is one the detection gate holds to firing");
    }

    private static DetectorType anAgentFedDetector() {
        return DetectorExposure.fedBy(DetectorFeed.AGENT).stream()
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("no detector is agent-fed"));
    }

    private static DetectorType unexposedIn(CorpusLane lane) {
        for (DetectorType candidate : DetectorType.values()) {
            if (!DetectorExposure.isExposed(candidate, lane)) {
                return candidate;
            }
        }
        throw new IllegalStateException(
                lane + " exposes every detector, so the exposure gate cannot be shown to fail");
    }
}
