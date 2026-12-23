package se.deversity.asynctest.agent;

import com.example.agentfixture.NullingStreamPublisher;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A field read with no lock while another thread nulls it under a lock: Apache CXF 4.2.4's
 * {@code HttpClientBodyPublisher.contentLength} (#1997), which tests the field for null and reads
 * through it, through the real field weaving. Each round gets a fresh publisher, as each CXF
 * request does; one worker asks for the length while the other closes.
 *
 * <p>What reports it is AtomicityValidator's lockset rule: a read that held no lock in a round
 * where another thread wrote under one. It reports the unlocked read, not the second read as such,
 * so a fix that copies the field to a local once is still reported; the fix that holds the
 * closer's lock is not, which the twin pins, with a canary that shows the twin's class is woven.
 *
 * <p>The third case pins a documented default (#2096): the same reads in a task handed to a pool by
 * code the agent does not weave, as the JDK's HttpClient hands a body publisher to its executor,
 * run on a thread no run owns, and nothing is reported unless
 * {@code -Dasynctest.attributeUnownedThreads=true} is set ({@code UnownedThreadAttributionWeavingTest}).
 */
@Tag("e2e")
class NullCheckThenDereferenceWeavingTest {

    private static final int ROUNDS = 50;

    private static AsyncFindings findings;
    private static final NullingStreamPublisher[] RACED = new NullingStreamPublisher[ROUNDS];
    private static final NullingStreamPublisher.Locked[] LOCKED = new NullingStreamPublisher.Locked[ROUNDS];
    private static final AtomicInteger RACED_TICKETS = new AtomicInteger();
    private static final AtomicInteger LOCKED_TICKETS = new AtomicInteger();
    private static final NullingStreamPublisher.OnAPool[] HANDED = new NullingStreamPublisher.OnAPool[ROUNDS];
    private static final AtomicInteger HANDED_TICKETS = new AtomicInteger();
    /** Created and given tasks in this class, which the agent does not weave. */
    private static final java.util.concurrent.ExecutorService UNWOVEN_POOL =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    static {
        for (int i = 0; i < ROUNDS; i++) {
            RACED[i] = new NullingStreamPublisher();
            LOCKED[i] = new NullingStreamPublisher.Locked();
            HANDED[i] = new NullingStreamPublisher.OnAPool();
        }
    }

    @BeforeAll
    static void attachWithFieldWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported, "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true");
        findings = AsyncFindings.collect();
    }

    @AsyncTest(threads = 2, invocations = ROUNDS, detectAll = true)
    void lengthAskedWhileAnotherThreadCloses() {
        int ticket = RACED_TICKETS.getAndIncrement();
        NullingStreamPublisher publisher = RACED[ticket / 2];
        if (ticket % 2 == 0) {
            for (int i = 0; i < 20; i++) {
                try {
                    publisher.contentLength();
                } catch (NullPointerException raced) {
                    // the defect itself; what is asserted is the report
                }
            }
        } else {
            publisher.close();
        }
    }

    @AsyncTest(threads = 2, invocations = ROUNDS, detectAll = true)
    void lengthAskedUnderTheClosersLock() {
        int ticket = LOCKED_TICKETS.getAndIncrement();
        NullingStreamPublisher.Locked publisher = LOCKED[ticket / 2];
        publisher.countACall();
        if (ticket % 2 == 0) {
            for (int i = 0; i < 20; i++) {
                publisher.contentLength();
            }
        } else {
            publisher.close();
        }
    }

    @AsyncTest(threads = 2, invocations = ROUNDS, detectAll = true)
    void lengthAskedInATaskUnwovenCodeHandsToAPool() throws Exception {
        int ticket = HANDED_TICKETS.getAndIncrement();
        NullingStreamPublisher.OnAPool publisher = HANDED[ticket / 2];
        if (ticket % 2 == 0) {
            UNWOVEN_POOL.submit(() -> {
                for (int i = 0; i < 20; i++) {
                    try {
                        publisher.contentLength();
                    } catch (NullPointerException raced) {
                        // the defect itself
                    }
                }
            }).get();
        } else {
            publisher.close();
        }
    }

    /** {@return whether any finding of any detector names {@code field}} */
    private static boolean anyFindingNames(String field) {
        return findings.violations().stream()
                .anyMatch(v -> (v.message() + v.attributes()).contains(field));
    }

    /** {@return whether a check/use finding names {@code field}, as {@code Owner.field:}} */
    private static boolean checkThenUseReportedOn(String field) {
        return findings.violationsFrom("AtomicityValidator").stream()
                .map(v -> String.valueOf(v.attributes().get("report")))
                .anyMatch(report -> report.contains(field + ": state changed between check/use"));
    }

    @AfterAll
    static void onlyTheUnlockedReadsAreReported() {
        try {
            assertTrue(checkThenUseReportedOn(NullingStreamPublisher.class.getName() + ".stream"),
                    "contentLength tests the field for null and reads through it with no lock while "
                            + "the other worker nulls it under the publisher's monitor; the woven "
                            + "reads and write must reach AtomicityValidator as a check/use window. "
                            + "Findings were: " + findings.violations());
            assertTrue(anyFindingNames(NullingStreamPublisher.Locked.class.getName() + ".calls"),
                    "the twin's unlocked counter must be reported, or the twin's silence below proves "
                            + "nothing: its class was not woven. Findings were: " + findings.violations());
            assertFalse(anyFindingNames(NullingStreamPublisher.Locked.class.getName() + ".stream"),
                    "the locked twin reads under the lock the close takes; a finding here is a false "
                            + "positive on the fix. Findings were: " + findings.violations());
            assertFalse(anyFindingNames(NullingStreamPublisher.OnAPool.class.getName() + ".stream"),
                    "reads in a task unwoven code hands to a pool run on a thread no run owns, and are "
                            + "dropped unless -Dasynctest.attributeUnownedThreads=true is set, which "
                            + "UnownedThreadAttributionWeavingTest covers: the default docs/agent/"
                            + "limitations.md states (#2096). Findings were: "
                            + findings.violations());
        } finally {
            findings.close();
        }
    }
}
