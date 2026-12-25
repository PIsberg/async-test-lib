package se.deversity.asynctest.agent;

import com.example.agentfixture.TimerCounterBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A {@code java.util.Timer} task runs on the timer's own thread, which the JDK starts and the agent
 * never saw start, so its accesses were dropped and a counter it shares unguarded with the thread
 * that scheduled it drew nothing (#1351). One worker per round, so the timer thread is the only
 * other thread that can race: a report on the unguarded counter means the timer thread was
 * attributed to the run, and the locked twin stays silent.
 */
@Tag("e2e")
class TimerTaskWeavingEndToEndTest {

    private static AsyncFindings findings;

    private static final TimerCounterBean UNGUARDED = new TimerCounterBean();
    private static final TimerCounterBean GUARDED = new TimerCounterBean();

    @BeforeAll
    static void attach() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true,collections=true");
        findings = AsyncFindings.collect();
    }

    @AsyncTest(threads = 1, invocations = 20, detectAll = true)
    void unguarded() throws InterruptedException {
        UNGUARDED.bumpBesideATimerTask();
    }

    @AsyncTest(threads = 1, invocations = 20, detectAll = true)
    void guarded() throws InterruptedException {
        GUARDED.bumpBesideATimerTaskUnderALock();
    }

    @AsyncTest(threads = 1, invocations = 20, detectAll = true)
    void unguardedInTheThirdRun() throws InterruptedException {
        UNGUARDED.bumpBesideTheThirdRun();
    }

    @AsyncTest(threads = 1, invocations = 20, detectAll = true)
    void guardedInTheThirdRun() throws InterruptedException {
        GUARDED.bumpBesideTheThirdRunUnderALock();
    }

    private static boolean reportedOn(String field) {
        return findings.violations().stream().anyMatch(v -> v.message().contains(field)
                || String.valueOf(v.attributes().get("report")).contains(field));
    }

    @AfterAll
    static void bothDirections() {
        try {
            assertTrue(reportedOn("TimerCounterBean.count"),
                    "the timer task and its scheduler bump count with no lock: " + findings.violations());
            assertFalse(reportedOn("TimerCounterBean.guardedCount"),
                    "both bumps of guardedCount hold one lock: " + findings.violations());
            assertTrue(reportedOn("TimerCounterBean.countInTheThirdRun"),
                    "a periodic task is followed beyond its first run: " + findings.violations());
            assertFalse(reportedOn("TimerCounterBean.guardedInTheThirdRun"),
                    "both bumps of guardedInTheThirdRun hold one lock: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
