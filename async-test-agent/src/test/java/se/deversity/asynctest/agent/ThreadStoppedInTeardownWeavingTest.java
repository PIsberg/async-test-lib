package se.deversity.asynctest.agent;

import com.example.agentfixture.BareThreadStartingBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Pins #1576 on the path users hit: a worker a fixture-owned pool starts through a woven
 * {@code Thread.start} in the body and stops in {@code @AfterEach} is no leak, and no daemon-hygiene
 * finding either (#1601), under {@code failOn = MEDIUM}. The run analyses
 * before {@code @AfterEach}, and reported every such worker as a VERDICT leak at HIGH, which failed
 * this test under {@code failOn = HIGH}; the leak twin, a thread nobody stops, is pinned by
 * {@code ThreadStoppedInTeardownTest} in the library.
 *
 * <p>Its own class, since {@code selfAttach} is at-most-once per JVM; {@code reuseForks=false} gives
 * it its own fork.
 */
@Tag("e2e")
class ThreadStoppedInTeardownWeavingTest {

    private static AsyncFindings findings;

    private final BareThreadStartingBean pool = new BareThreadStartingBean();
    private final CountDownLatch stop = new CountDownLatch(1);
    private final List<Thread> workers = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void attachWithThreadWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported, "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,collections=true,fields=true");
        findings = AsyncFindings.collect();
    }

    @AsyncTest(threads = 2, invocations = 3,
            includes = {DetectorType.THREAD_LEAKS, DetectorType.DAEMON_THREAD_HYGIENE}, failOn = FailOn.MEDIUM)
    void fixtureOwnedPoolStoppedInTeardown() {
        workers.add(pool.startBare(() -> {
            try {
                stop.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
    }

    @AfterEach
    void stopThePool() throws InterruptedException {
        stop.countDown();
        for (Thread worker : workers) {
            worker.join(2_000);
        }
    }

    @AfterAll
    static void nothingLeaked() {
        try {
            assertTrue(findings != null, "the agent never attached");
            assertFalse(findings.violations().stream().anyMatch(v -> v.detector().contains("ThreadLeak")),
                    "the pool's workers were stopped in @AfterEach, after analysis; reporting them is "
                            + "the #1576 false positive: " + findings.violations());
            assertFalse(findings.violations().stream().anyMatch(v -> v.detector().contains("DaemonThreadHygiene")),
                    "the same workers, started with no daemon decision, were stopped in @AfterEach; "
                            + "reporting them as still alive is the #1601 false positive: "
                            + findings.violations());
        } finally {
            if (findings != null) {
                findings.close();
            }
        }
    }
}
