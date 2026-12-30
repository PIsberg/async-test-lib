package se.deversity.asynctest.agent;

import com.example.agentfixture.ExecutorUsingBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * An executor the code creates and leaks, and a failing task whose future it drops, found through
 * the real weaver with nothing recorded.
 *
 * <p>{@code ExecutorFeedSparesCorrectUseTest} runs the closing and inspecting twins of the same
 * fixture in a class of their own, so each class's findings belong to its own rows.
 */
@Tag("e2e")
class ExecutorFeedWeavingTest {

    private static AsyncFindings findings;
    private static ExecutorService shared;
    private static ScheduledExecutorService scheduler;
    private static final ExecutorUsingBean BEAN = new ExecutorUsingBean();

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
        // Made here, on the JUnit thread outside any run, so it is no run's to shut down.
        shared = Executors.newFixedThreadPool(2);
        scheduler = Executors.newScheduledThreadPool(2);
        findings = AsyncFindings.collect();
    }

    @AsyncTest(threads = 2, invocations = 5, includes = DetectorType.EXECUTOR_SHUTDOWN)
    void poolLeftRunning() throws Exception {
        BEAN.leakPool();
    }

    @AsyncTest(threads = 2, invocations = 5, includes = DetectorType.FUTURE_IGNORED)
    void failingSubmitDiscarded() {
        BEAN.dropFailingSubmit(shared);
    }

    @AsyncTest(threads = 2, invocations = 5, includes = DetectorType.FUTURE_IGNORED)
    void failingScheduleDiscarded() {
        BEAN.dropFailingSchedule(scheduler);
    }

    @AsyncTest(threads = 2, invocations = 5, includes = DetectorType.FUTURE_IGNORED)
    void periodicTaskThatThrows() throws InterruptedException {
        BEAN.scheduleFailingHeartbeat(scheduler);
    }

    @AfterAll
    static void bothAreReported() {
        try {
            assertFalse(findings.violationsFrom("ExecutorShutdown").isEmpty(),
                    "ExecutorUsingBean.leakPool makes a pool through Executors on a run thread and "
                            + "leaves it running. Nothing was reported, so the woven factory did "
                            + "not declare it: check the Executors rows in "
                            + "ConcurrencyUtilSubstitutionTable.CONCURRENCY_ENTRIES and "
                            + "AgentConcurrencyUtilHooks.created. Findings were: "
                            + findings.violations());
            assertTrue(findings.violationsFrom("ExecutorShutdown").stream()
                            .flatMap(v -> v.sites().stream())
                            .anyMatch(s -> s.className().endsWith("ExecutorUsingBean")
                                    && "leakPool".equals(s.methodName())),
                    "the leaked pool's finding must say where it was made, ExecutorUsingBean.leakPool, "
                            + "not the woven factory's hook (#1727). Findings were: "
                            + findings.violations());
            assertFalse(findings.violationsFrom("FutureIgnored").isEmpty(),
                    "dropFailingSubmit discards the future of a task that throws. Nothing was "
                            + "reported, so the POP after submit did not reach "
                            + "submitResultDiscarded: check its whenResultDiscarded row. Findings "
                            + "were: " + findings.violations());
            assertTrue(findings.violationsFrom("FutureIgnored").stream()
                            .anyMatch(v -> String.valueOf(v.attributes().get("report"))
                                    .contains("Periodic task scheduled by "
                                            + "ScheduledExecutorService.scheduleAtFixedRate")),
                    "scheduleFailingHeartbeat schedules a task that throws, which ends the "
                            + "schedule. Nothing was reported, so the woven scheduleAtFixedRate "
                            + "never reached FutureIgnoredDetector.recordPeriodic (#1254). "
                            + "Findings were: " + findings.violations());
            assertTrue(findings.violationsFrom("FutureIgnored").stream()
                            .anyMatch(v -> String.valueOf(v.attributes().get("report"))
                                    .contains("Future returned by ScheduledExecutorService.schedule was discarded")),
                    "dropFailingSchedule discards the future of a one-shot task that throws. Nothing "
                            + "was reported, so the POP after schedule did not reach "
                            + "scheduleResultDiscarded: check the schedule rows' whenResultDiscarded "
                            + "(#1281). Findings were: " + findings.violations());
        } finally {
            findings.close();
            ExecutorUsingBean.LEFT_RUNNING.forEach(ExecutorService::shutdownNow);
            shared.shutdownNow();
            scheduler.shutdownNow();
        }
    }
}
