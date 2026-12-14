package se.deversity.asynctest.agent;

import com.example.agentfixture.Dispatchers;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A dispatcher loop that stops on the interrupt flag its own task set is reported; one stopped from
 * outside, and one that clears the flag after each task, are not (#1964).
 *
 * <p>MBassador's dispatcher treats an {@code InterruptedException} from {@code take()} as shutdown.
 * A handler that restores the interrupt flag makes the next {@code take()} throw at once, and once
 * every dispatcher has ended, async messages queue up and are never delivered. Nothing was
 * reported. A loop stopped from outside is the catch doing its job, and must stay silent.
 */
@Tag("e2e")
class LoopStoppedByItsOwnInterruptTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void attachWithHandlerWeaving() {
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
        findings = AsyncFindings.collect();
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void aTaskSetsTheDispatchersFlag() throws InterruptedException {
        assertEquals(0, Dispatchers.ownTask(), "the dispatcher ended before the second task");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void theDispatcherIsShutDown() throws InterruptedException {
        assertTrue(Dispatchers.shutDown(), "the interrupt from outside stopped the dispatcher");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void theDispatcherClearsTheFlagAfterEachTask() throws InterruptedException {
        assertEquals(2, Dispatchers.clearing(), "clearing the flag kept the dispatcher running");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void aShutdownIsRestoredTwice() throws InterruptedException {
        assertTrue(Dispatchers.restoredTwice(), "the shutdown stopped the dispatcher");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void aShutdownIsSavedAndRestored() throws InterruptedException {
        assertTrue(Dispatchers.savedAndRestored(), "the shutdown stopped the dispatcher");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void aTaskSetsTheFlagInATryWithResources() throws InterruptedException {
        assertEquals(0, Dispatchers.ownTaskInTryWithResources(), "the dispatcher ended before the second task");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void aTaskSetsTheFlagUnderALockReleasedInAFinally() throws InterruptedException {
        assertEquals(0, Dispatchers.ownTaskUnderALock(), "the dispatcher ended before the second task");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void aTaskSetsTheFlagThroughAMethodReference() throws InterruptedException {
        assertEquals(0, Dispatchers.ownTaskThroughAMethodReference(), "the dispatcher ended before the second task");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void theDispatcherIsShutDownThroughAMethodReference() throws InterruptedException {
        assertTrue(Dispatchers.shutDownThroughAMethodReference(), "the interrupt from outside stopped the dispatcher");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void aTaskSetsTheFlagThroughAnUnboundReference() throws InterruptedException {
        assertEquals(0, Dispatchers.ownTaskThroughAnUnboundReference(), "the dispatcher ended before the second task");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void aTaskSetsTheFlagThroughAMarkedReference() throws InterruptedException {
        assertEquals(0, Dispatchers.ownTaskThroughAMarkedReference(), "the dispatcher ended before the second task");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void aTaskSetsTheFlagThroughAMarkedUnboundReference() throws InterruptedException {
        assertEquals(0, Dispatchers.ownTaskThroughAMarkedUnboundReference(),
                "the dispatcher ended before the second task");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void theDispatcherIsShutDownThroughAMarkedReference() throws InterruptedException {
        assertTrue(Dispatchers.shutDownThroughAMarkedReference(), "the interrupt from outside stopped the dispatcher");
    }

    /** A serializable reference is left as javac linked it, so it still reads back (#2146). */
    @org.junit.jupiter.api.Test
    void aSerializableReferenceStillReadsBack() throws Exception {
        assertTrue(Dispatchers.serializableReferenceRoundTrips(), "the deserialized Thread::interrupt interrupted");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void theDispatcherIsShutDownThroughAnUnboundReference() throws InterruptedException {
        assertTrue(Dispatchers.shutDownThroughAnUnboundReference(), "the interrupt from outside stopped the dispatcher");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void aTaskSetsTheFlagThroughASuperReference() throws InterruptedException {
        assertEquals(0, Dispatchers.ownTaskThroughASuperReference(), "the dispatcher ended before the second task");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void theDispatcherIsShutDownThroughASuperCall() throws InterruptedException {
        assertTrue(Dispatchers.shutDownThroughASuperCall(), "the interrupt from outside stopped the dispatcher");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void aTaskSetsTheFlagThroughASuperCall() throws InterruptedException {
        assertEquals(0, Dispatchers.ownTaskThroughASuperCall(), "the dispatcher ended before the second task");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void aTaskSetsTheFlagThroughAnOverridingReference() throws InterruptedException {
        assertEquals(0, Dispatchers.ownTaskThroughAnOverridingReference(), "the dispatcher ended before the second task");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void theDispatcherIsShutDownThroughAnOverride() throws InterruptedException {
        assertTrue(Dispatchers.shutDownThroughAnOverride(), "the override closed and stopped the dispatcher");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void theDispatcherIsShutDownThroughAReferenceToAnOverride() throws InterruptedException {
        assertTrue(Dispatchers.shutDownThroughAReferenceToAnOverride(), "the override closed and stopped the dispatcher");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void theDispatcherIsShutDownThroughAHelperOverride() throws InterruptedException {
        assertTrue(Dispatchers.shutDownThroughAnIndirectOverride(0), "the override closed and stopped the dispatcher");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void theDispatcherIsShutDownThroughALambdaOverride() throws InterruptedException {
        assertTrue(Dispatchers.shutDownThroughAnIndirectOverride(1), "the override closed and stopped the dispatcher");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void aTaskSetsTheFlagThroughAHelperOverride() throws InterruptedException {
        assertEquals(0, Dispatchers.ownTaskThroughAHelperOverride(), "the dispatcher ended before the second task");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void theDispatcherIsShutDownThroughASuperReferenceOverride() throws InterruptedException {
        assertTrue(Dispatchers.shutDownThroughAnIndirectOverride(4), "the override closed and stopped the dispatcher");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void aTaskSetsTheFlagThroughALambdaOverride() throws InterruptedException {
        assertEquals(0, Dispatchers.ownTaskThroughALambdaOverride(), "the dispatcher ended before the second task");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void aTaskInterruptsItsSupervisor() throws InterruptedException {
        assertEquals(0, Dispatchers.ownTaskThroughASupervisor(false), "the dispatcher ended before the second task");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void anOverridingWorkersTaskInterruptsItsSupervisor() throws InterruptedException {
        assertEquals(0, Dispatchers.ownTaskThroughASupervisorOfAnOverridingWorker(), "the worker ended before the second task");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void aTaskInterruptsItsSupervisorThroughAReference() throws InterruptedException {
        assertEquals(0, Dispatchers.ownTaskThroughASupervisor(true), "the dispatcher ended before the second task");
    }

    /** Clears the calling thread's flag in this class, which the agent does not weave (#2117). */
    private static void clearUnwoven() {
        boolean wasSet = Thread.interrupted();
        assertTrue(wasSet, "the task set the flag before handing it here");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true)
    void aTasksFlagIsClearedInUnwovenCode() throws InterruptedException {
        assertEquals(2, Dispatchers.clearedElsewhere(LoopStoppedByItsOwnInterruptTest::clearUnwoven),
                "the unwoven clear kept the dispatcher running until the shutdown");
    }

    @AfterAll
    static void onlyTheLoopItsOwnTaskStoppedIsReported() {
        try {
            assertTrue(loopExitReportedOn("stopsOnItsOwnTask"),
                    "the dispatcher ended on a flag its own task set; findings were: "
                            + findings.violations());
            assertTrue(loopExitReportedOn("stopsInATryWithResources"),
                    "the resource's catch rethrew the same interrupt to the loop's; findings were: "
                            + findings.violations());
            assertTrue(loopExitReportedOn("stopsUnderALock"),
                    "the interrupt passed through the finally's unlock() to the loop's catch; the "
                            + "probe before unlock() must not drop the task's flag (#2117 review); "
                            + "findings were: " + findings.violations());
            assertTrue(loopExitReportedOn("stopsOnAMethodReference"),
                    "the dispatcher ended on a flag it set through self::interrupt (#2118); findings were: "
                            + findings.violations());
            assertTrue(loopExitReportedOn("stopsOnAnUnboundReference"),
                    "the dispatcher ended on a flag its task set through an unbound Thread::interrupt (#2146); "
                            + "findings were: " + findings.violations());
            assertTrue(loopExitReportedOn("stopsOnAMarkedReference"),
                    "the dispatcher ended on a flag it set through self::interrupt cast to a marker interface, an "
                            + "altMetafactory link (#2146); findings were: " + findings.violations());
            assertTrue(loopExitReportedOn("stopsOnAMarkedUnboundReference"),
                    "the dispatcher ended on a flag its task set through a marked unbound Thread::interrupt (#2146); "
                            + "findings were: " + findings.violations());
            assertFalse(loopExitReportedOn("stopsWhenShutDownByAMarkedReference"),
                    "a marked dispatcher::interrupt run on another thread is the stop signal (#2146); findings were: "
                            + findings.violations());
            assertTrue(loopExitReportedOn("stopsOnASuperReference"),
                    "the dispatcher ended on a flag it set through super::interrupt (#2146); findings were: "
                            + findings.violations());
            assertFalse(loopExitReportedOn("stopsWhenShutDownByAnUnboundReference"),
                    "Thread::interrupt applied to the dispatcher on another thread is the stop signal (#2146); "
                            + "findings were: " + findings.violations());
            assertTrue(loopExitReportedOn("stopsOnASuperCall"),
                    "the dispatcher ended on a flag its task set through super.interrupt() (#2146 review); "
                            + "findings were: " + findings.violations());
            assertTrue(loopExitReportedOn("stopsOnAnOverridingReference"),
                    "the dispatcher ended on a flag its task set through a reference to its interrupt() override "
                            + "(#2146 review); findings were: " + findings.violations());
            assertFalse(loopExitReportedOn("stopsWhenShutDownThroughAnOverride"),
                    "an override's super.interrupt() inside a shutdown from another thread is the stop signal, "
                            + "not a second set (#2146 review); findings were: " + findings.violations());
            assertFalse(loopExitReportedOn("stopsWhenShutDownByAReferenceToAnOverride"),
                    "a reference to an override run on another thread is the stop signal (#2146 review); "
                            + "findings were: " + findings.violations());
            assertFalse(loopExitReportedOn("stopsWhenShutDownThroughAHelperOverride"),
                    "an override's helper calling super.interrupt() during a shutdown from another thread is "
                            + "the stop signal, not a second set (#2150); findings were: " + findings.violations());
            assertFalse(loopExitReportedOn("stopsWhenShutDownThroughALambdaOverride"),
                    "an override's lambda calling super.interrupt() during a shutdown from another thread is "
                            + "the stop signal, not a second set (#2150); findings were: " + findings.violations());
            assertTrue(loopExitReportedOn("stopsOnAHelperOverridingReference"),
                    "the dispatcher ended on a flag its task set through an override with a helper (#2150); "
                            + "findings were: " + findings.violations());
            assertFalse(loopExitReportedOn("stopsWhenShutDownThroughASuperReferenceOverride"),
                    "an override's super::interrupt during a shutdown from another thread is the stop "
                            + "signal, not a second set (#2150 review); findings were: " + findings.violations());
            assertTrue(loopExitReportedOn("stopsOnALambdaOverridingReference"),
                    "the dispatcher ended on a flag its task set through an override with a lambda (#2150 "
                            + "review); findings were: " + findings.violations());
            assertTrue(loopExitReportedOn("stopsWhenItsSupervisorInterruptsIt"),
                    "the dispatcher's own task interrupted it inside its supervisor's interrupt(), an "
                            + "override of another thread (#2150 review); findings were: " + findings.violations());
            assertTrue(loopExitReportedOn("stopsWhenItsSupervisorInterruptsAnOverridingWorker"),
                    "a worker whose class overrides interrupt() was interrupted by its own task inside its "
                            + "supervisor's override, another class's (#2150 review 2); findings were: "
                            + findings.violations());
            assertTrue(loopExitReportedOn("stopsWhenItsSupervisorInterruptsThroughAReference"),
                    "the dispatcher's own task interrupted it through Thread::interrupt inside its "
                            + "supervisor's override (#2150 review); findings were: " + findings.violations());
            assertFalse(loopExitReportedOn("stopsWhenShutDownBySuper"),
                    "super.interrupt() called on another thread is the stop signal (#2146); findings were: "
                            + findings.violations());
            assertFalse(loopExitReportedOn("stopsWhenShutDownByAReference"),
                    "dispatcher::interrupt run on another thread is the stop signal (#2118); findings were: "
                            + findings.violations());
            assertFalse(loopExitReportedOn("stopsAfterARestoredShutdown"),
                    "the flag the task restored twice was the shutdown's; findings were: "
                            + findings.violations());
            assertFalse(loopExitReportedOn("stopsAfterASavedFlag"),
                    "the flag the task saved and restored was the shutdown's; findings were: "
                            + findings.violations());
            assertFalse(loopExitReportedOn("stopsWhenShutDown"),
                    "an interrupt from outside is the loop's stop signal; findings were: "
                            + findings.violations());
            assertFalse(loopExitReportedOn("stopsAfterAClearElsewhere"),
                    "code the agent does not weave cleared the task's flag before the next take, so the "
                            + "stop came from outside (#2117); findings were: " + findings.violations());
            assertFalse(loopExitReportedOn("clearsAfterEachTask"),
                    "the loop cleared the task's flag, so the stop came from outside; findings were: "
                            + findings.violations());
        } finally {
            findings.close();
        }
    }

    /** {@return whether an interrupt finding names the loop method {@code loop}} */
    private static boolean loopExitReportedOn(String loop) {
        return findings.violations().stream()
                .filter(v -> v.detector().contains("Interrupt"))
                .map(v -> v.message() + v.attributes())
                .anyMatch(m -> m.contains(Dispatchers.class.getName() + "." + loop + ":")
                        && m.contains("set itself"));
    }
}
