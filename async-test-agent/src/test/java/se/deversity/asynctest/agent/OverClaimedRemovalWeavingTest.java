package se.deversity.asynctest.agent;

import com.example.agentfixture.ClaimingMap;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.DetectorType;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A conditional {@code ConcurrentMap} operation that reports success to more than one racing caller
 * (#2033): Apache Geode 2.0.4's {@code Region.remove(key, value)} answered {@code true} to every
 * thread racing on one present entry. In a correct map each successful removal needs an entry to
 * exist, so per key and round the successful removals cannot outnumber the creations by more than
 * the one entry that may have been there when the round began. The broken map breaks that; its
 * twin, which hands back the delegate's own answer, must stay silent.
 *
 * <p>Own class, because {@code selfAttach} is at most once per JVM; {@code forkEvery=1} gives it
 * its own JVM.
 */
@Tag("e2e")
class OverClaimedRemovalWeavingTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void attach() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported, "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,collections=true");
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void close() {
        if (findings != null) {
            findings.close();
        }
    }

    private static AsyncTestConfig config() {
        return AsyncTestConfig.builder().threads(8).invocations(40).useVirtualThreads(false)
                .includes(new DetectorType[] {DetectorType.CONCURRENT_MAP_CHECK_THEN_ACT})
                .timeoutMs(60_000).licenseMockMode(true).build();
    }

    /** {@return how many over-claimed removals the collector holds, from every run of this class so far} */
    private static long overClaims() {
        return findings.violationsFrom("NonAtomicConcurrentMapUpdateDetector").stream()
                .map(v -> String.valueOf(v.attributes().get("report")))
                .filter(report -> report.contains("succeeded more often than there were entries to remove"))
                .count();
    }

    @Test
    void aRemovalThatAnswersTrueToEveryRacerIsReported() throws Throwable {
        ClaimingMap map = new ClaimingMap(true);
        AtomicInteger removed = new AtomicInteger();
        long before = overClaims();
        AsyncTestRunner.run(config(), () -> removed.addAndGet(ClaimingMap.claimAndRelease(map)));
        assertTrue(overClaims() > before, "removals told true outnumbered the entries created ("
                + removed.get() + " removals over 40 rounds); findings were: " + findings.violations());
    }

    @Test
    void aRemovalByKeyThatHandsTheValueToEveryRacerIsReported() throws Throwable {
        ClaimingMap map = new ClaimingMap(true);
        long before = overClaims();
        AsyncTestRunner.run(config(), () -> ClaimingMap.putAndRelease(map));
        assertTrue(overClaims() > before, "a put that found nothing creates, a remove(key) with a value removes: "
                + findings.violations());
    }

    @Test
    void aMapAComputeCreatesEntriesInIsNotJudged() throws Throwable {
        ClaimingMap map = new ClaimingMap(false);
        long before = overClaims();
        AsyncTestRunner.run(config(), () -> ClaimingMap.claimComputeAndRelease(map));
        assertEquals(before, overClaims(), "compute created entries the count never saw: " + findings.violations());
    }

    @Test
    void aRemovalThatHandsBackTheMapsOwnAnswerIsSilent() throws Throwable {
        ClaimingMap map = new ClaimingMap(false);
        long before = overClaims();
        AsyncTestRunner.run(config(), () -> ClaimingMap.claimAndRelease(map));
        assertEquals(before, overClaims(), "each removal needed an entry: " + findings.violations());
    }
}
