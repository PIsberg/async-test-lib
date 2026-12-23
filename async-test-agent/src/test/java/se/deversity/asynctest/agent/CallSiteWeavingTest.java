package se.deversity.asynctest.agent;

import com.example.agentfixture.CallSiteBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.report.Violation;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A finding decided at the end of a run names the line of the call behind it (#1828): the weaver
 * hands the hook the place as a constant, since no stack names it any more when the run is judged.
 */
@Tag("e2e")
class CallSiteWeavingTest {

    private final CallSiteBean bean = new CallSiteBean();

    @BeforeAll
    static void attachWithCollectionWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,collections=true");
    }

    @Test
    void aLockLeftHeldNamesTheLockCall() throws Throwable {
        names("held since", "lockAndForget", run(DetectorType.LOCK_LEAKS, bean::lockAndForget));
    }

    @Test
    void aLockLeftHeldNamesTheTryLockCall() throws Throwable {
        names("held since", "tryLockAndForget", run(DetectorType.LOCK_LEAKS, bean::tryLockAndForget));
    }

    /** A method reference is called from a class the JVM makes, so the hook without a place runs. */
    @Test
    void aLockTakenThroughAReferenceIsReportedWithoutAPlace() throws Throwable {
        List<Violation> found = run(DetectorType.LOCK_LEAKS, bean::lockThroughAReference);
        assertFalse(found.isEmpty(), "the leak itself is still seen");
        assertTrue(found.stream().allMatch(v -> v.sites().isEmpty()), found.toString());
    }

    @Test
    void aDroppedSubmitNamesTheSubmit() throws Throwable {
        names("submitted", "dropSubmit", run(DetectorType.FUTURE_IGNORED, () -> onAPool(bean::dropSubmit)));
    }

    @Test
    void aDroppedScheduleNamesTheSchedule() throws Throwable {
        names("submitted", "dropSchedule", run(DetectorType.FUTURE_IGNORED, () -> onAPool(bean::dropSchedule)));
    }

    @Test
    void aFailedHeartbeatNamesItsSchedule() throws Throwable {
        names("submitted", "heartbeat", run(DetectorType.FUTURE_IGNORED, () -> onAPool(pool -> {
            java.util.concurrent.ScheduledFuture<?> beat = bean.heartbeat(pool);
            for (int i = 0; i < 5_000 && !beat.isDone(); i++) {
                Thread.sleep(1);
            }
        })));
    }

    @Test
    void aDroppedRootFutureNamesTheCallThatStartedIt() throws Throwable {
        names("submitted", "dropAsync",
                run(DetectorType.COMPLETABLE_FUTURE_EXCEPTIONS, () -> onAPool(bean::dropAsync)));
    }

    @Test
    void aStaleThreadLocalNamesTheSetThatLeftIt() throws Throwable {
        names("set", "enter", run(DetectorType.THREAD_LOCAL_LEAKS, () -> onAPool(bean::leaveATenant)));
    }

    private interface OnAPool {
        void use(ScheduledExecutorService pool) throws Exception;
    }

    /** Runs {@code body} with a pool of one thread and waits for every task to end. */
    private static void onAPool(OnAPool body) throws Exception {
        ScheduledExecutorService pool = Executors.newSingleThreadScheduledExecutor();
        try {
            body.use(pool);
        } finally {
            pool.shutdown();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS), "premise: the tasks ended");
        }
    }

    private static List<Violation> run(DetectorType detector, AsyncTestRunner.Body body) throws Throwable {
        try (AsyncFindings findings = AsyncTestRunner.run(
                AsyncTestConfig.builder().threads(1).invocations(1).licenseMockMode(true)
                        .includes(new DetectorType[] {detector}).build(), body)) {
            return findings.violations();
        }
    }

    /** Asserts that a finding names the call the bean marked last, in the text and as a site. */
    private static void names(String what, String method, List<Violation> found) {
        String expected = "accessed at: " + what + " CallSiteBean." + method + "(CallSiteBean.java:"
                + CallSiteBean.line + ")";
        assertTrue(found.stream().anyMatch(v -> String.valueOf(v.attributes().get("report")).contains(expected)
                        || v.toString().contains(expected)),
                "no report has \"" + expected + "\", so the weaver pushed no place, or the wrong one: " + found);
        assertEquals(List.of(CallSiteBean.line), found.stream().flatMap(v -> v.sites().stream())
                .filter(s -> s.methodName().equals(method)).map(s -> s.lineNumber()).distinct().toList(),
                "the structured finding carries the same place: " + found);
    }
}
