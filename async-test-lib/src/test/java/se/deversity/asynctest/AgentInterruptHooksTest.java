package se.deversity.asynctest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.GradedFindings;
import se.deversity.asynctest.diagnostics.InterruptMonitor;
import se.deversity.asynctest.diagnostics.TrustTier;
import se.deversity.asynctest.diagnostics.InterruptSwallowingDetector;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A swallowing {@code InterruptedException} handler the agent found, reaching both interrupt
 * detectors through the hook alone.
 *
 * <p>The agent inserts the call at the start of a method whose handler neither rethrows nor
 * restores the flag. {@code INTERRUPT_MISHANDLING} is in the default preset and
 * {@code INTERRUPT_SWALLOWING} is not, so both hear it; each reports a location once however often
 * the method runs.
 */
class AgentInterruptHooksTest {

    private static AsyncTestContext installed() {
        AsyncTestContext context =
                new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        AsyncTestContext.install(context);
        return context;
    }

    @Test
    @DisplayName("a swallowing handler's method entered in a run is reported by both detectors, once")
    void bothDetectorsReportTheLocationOnce() throws InterruptedException {
        installed();
        try {
            String locations = "com.example.Poller.poll:42,com.example.Poller.drain:57";
            AgentThreadHooks.interruptSwallowingMethodEntered(locations);
            AgentThreadHooks.interruptSwallowingMethodEntered(locations);
            Thread other = new Thread(() -> { }, "other");
            other.start();
            other.join();

            InterruptSwallowingDetector.InterruptSwallowingReport swallowing =
                    AsyncTestContext.interruptSwallowingDetector().analyze();
            assertTrue(swallowing.hasIssues(), swallowing.toString());
            assertEquals(2, swallowing.structuredViolations.size(),
                    "two handlers, each once, however often the method ran: " + swallowing);
            assertTrue(swallowing.toString().contains("com.example.Poller.poll:42"),
                    swallowing.toString());

            InterruptMonitor.InterruptReport mishandling =
                    AsyncTestContext.interruptMonitor().analyze();
            assertEquals(2, mishandling.ignoredInterrupts.size(),
                    "INTERRUPT_MISHANDLING, the one the default preset runs, names each handler "
                            + "once too: " + mishandling);
            assertTrue(mishandling.toString().contains("com.example.Poller.drain:57"),
                    mishandling.toString());
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("outside a run the hook does nothing")
    void outsideARunNothingIsRecorded() {
        AgentThreadHooks.interruptSwallowingMethodEntered("com.example.Poller.poll:42");
        AsyncTestContext context = installed();
        try {
            assertFalse(AsyncTestContext.interruptSwallowingDetector().analyze().hasIssues(),
                    "woven code runs in plenty of places with no test in progress, and this "
                            + "run's detector was not even built then");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a retrying handler's method is a prompt; the handler running twice in one call is a fact (#2009)")
    void aRetryingHandlerIsAPromptUntilItRetries() {
        installed();
        try {
            String location = "com.example.Engine.collect:31";
            AgentThreadHooks.interruptRetryingMethodEntered(location);
            AgentThreadHooks.interruptRetryingFlagRestored(location, location); // one interrupt, one run: a restore
            AgentThreadHooks.interruptRetryingMethodEntered(location);
            AgentThreadHooks.interruptRetryingFlagRestored(location, location);

            InterruptMonitor.InterruptReport once = AsyncTestContext.interruptMonitor().analyze();
            assertTrue(once.toString().contains(location), once.toString());
            assertEquals(List.of(TrustTier.PROMPT), tiers(once),
                    "each call ran the handler once, which a loop that restores and stops would too: "
                            + once);

            AgentThreadHooks.interruptRetryingMethodEntered(location);
            AgentThreadHooks.interruptRetryingFlagRestored(location, location);
            AgentThreadHooks.interruptRetryingFlagRestored(location, location); // the retried call threw at once

            InterruptMonitor.InterruptReport twice = AsyncTestContext.interruptMonitor().analyze();
            assertEquals(List.of(TrustTier.FACT), tiers(twice),
                    "the handler restored again in the same call: the retry threw at once and the loop "
                            + "went on without it. One finding, the prompt replaced: " + twice);
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("another woven method entered between two restores does not start a new call of the first (#2009)")
    void anotherMethodBetweenTwoRestoresKeepsTheCall() {
        installed();
        try {
            String outer = "com.example.Engine.collect:31";
            String inner = "com.example.Shard.fetch:12";
            AgentThreadHooks.interruptRetryingMethodEntered(outer);
            AgentThreadHooks.interruptRetryingFlagRestored(outer, outer);
            AgentThreadHooks.interruptRetryingMethodEntered(inner); // the loop body calls another one
            AgentThreadHooks.interruptRetryingFlagRestored(outer, outer);

            InterruptMonitor.InterruptReport report = AsyncTestContext.interruptMonitor().analyze();
            assertTrue(report.toString().contains(outer + " restored"), report.toString());
            assertEquals(List.of(TrustTier.FACT, TrustTier.PROMPT), tiers(report),
                    "the outer handler restored twice in one call of its method; the inner one only "
                            + "ran: " + report);
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    private static final String LOOP = "com.example.Dispatcher.run:20";
    private static final String TASK = "com.example.Handler.on:7";

    private static List<String> loopExits() {
        InterruptMonitor.InterruptReport report = AsyncTestContext.interruptMonitor().analyze();
        return report.toString().lines().filter(line -> line.contains(LOOP)).toList();
    }

    @Test
    @DisplayName("a loop that stops on the flag its own task set is reported, naming both places (#1964)")
    void aLoopStoppedByItsOwnTasksInterruptIsAFact() {
        installed();
        try {
            AgentThreadHooks.interruptSetOnThisThread(TASK);          // the task restores the flag
            AgentThreadHooks.interruptCaught(new InterruptedException(), LOOP); // take() throws at once

            InterruptMonitor.InterruptReport report = AsyncTestContext.interruptMonitor().analyze();
            assertTrue(report.hasIssues(), report.toString());
            String text = report.toString();
            assertTrue(text.contains(LOOP) && text.contains(TASK)
                            && text.contains(Thread.currentThread().getName()),
                    "the finding names the loop, the code that set the flag and the thread: " + text);
            assertEquals(List.of(TrustTier.FACT), tiers(report),
                    "the loop was seen to stop on a flag this thread set: " + report);
            assertEquals(1, report.structuredViolations.size(), report.structuredViolations.toString());
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a loop stopped by an interrupt from outside is its shutdown, not a finding (#1964)")
    void aLoopStoppedFromOutsideIsSilent() {
        installed();
        try {
            AgentThreadHooks.interruptCaught(new InterruptedException(), LOOP);
            assertEquals(List.of(), loopExits(), "nothing on this thread set the flag");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a task that passes on a shutdown interrupt it caught does not make the stop its own (#1964)")
    void aRestoredOutsideInterruptStaysOutside() {
        installed();
        try {
            AgentThreadHooks.interruptCaught(new InterruptedException(), null); // the task's sleep, interrupted by shutdown
            AgentThreadHooks.interruptSetOnThisThread(TASK);                    // the task restores it, correctly
            AgentThreadHooks.interruptCaught(new InterruptedException(), LOOP);
            assertEquals(List.of(), loopExits(),
                    "the restored flag came from the interrupt the task caught, which nothing here sent");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a flag this thread set, caught and restored again, still stops the loop as its own (#1964)")
    void aRestoredOwnInterruptStaysOwn() {
        installed();
        try {
            AgentThreadHooks.interruptSetOnThisThread(TASK);
            AgentThreadHooks.interruptCaught(new InterruptedException(), null); // the task's next sleep throws
            AgentThreadHooks.interruptSetOnThisThread("com.example.Handler.on:9"); // and it restores
            AgentThreadHooks.interruptCaught(new InterruptedException(), LOOP);
            List<String> exits = loopExits();
            assertEquals(1, exits.size(), AsyncTestContext.interruptMonitor().analyze().toString());
            assertTrue(exits.get(0).contains(TASK), "the origin is where the flag was first set: " + exits);
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a flag the task's own catch consumed, or Thread.interrupted() cleared, is gone before the loop stops (#1964)")
    void aConsumedOrClearedFlagIsGone() {
        installed();
        try {
            AgentThreadHooks.interruptSetOnThisThread(TASK);
            AgentThreadHooks.interruptCaught(new InterruptedException(), null); // swallowed by the task
            AgentThreadHooks.interruptCaught(new InterruptedException(), LOOP); // later, the shutdown
            AgentThreadHooks.interruptSetOnThisThread(TASK);
            AgentThreadHooks.interruptFlagCleared();                            // the loop clears after each task
            AgentThreadHooks.interruptCaught(new InterruptedException(), LOOP);
            assertEquals(List.of(), loopExits(), "neither stop came from a flag still set by this thread");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a catch of Exception that took something else leaves the flag as it was (#1964)")
    void anotherExceptionDoesNotConsumeTheFlag() {
        installed();
        try {
            AgentThreadHooks.interruptSetOnThisThread(TASK);
            AgentThreadHooks.interruptCaught(new IllegalStateException(), null);
            AgentThreadHooks.interruptCaught(new InterruptedException(), LOOP);
            assertEquals(1, loopExits().size(), AsyncTestContext.interruptMonitor().analyze().toString());
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a flag set before this run is not this run's (#1964)")
    void aFlagSetInAnEarlierRunIsForgotten() {
        installed();
        AgentThreadHooks.interruptSetOnThisThread(TASK);
        AsyncTestContext.uninstall();
        AgentThreadHooks.interruptSetOnThisThread(TASK); // outside any run
        installed();
        try {
            AgentThreadHooks.interruptCaught(new InterruptedException(), LOOP);
            assertEquals(List.of(), loopExits(), "the flag was set while another run, or none, was in place");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    private static List<TrustTier> tiers(InterruptMonitor.InterruptReport report) {
        return report.grades().stream().map(GradedFindings.Grade::tier).toList();
    }
}
