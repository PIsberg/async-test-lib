package se.deversity.asynctest.agent;

import com.example.agentfixture.QueueMapBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import java.util.List;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A job lost when a thread drops the queue holding it with {@code remove(key, queue)} after seeing
 * it empty (#2115), found through the real weaver in code that records nothing.
 *
 * <p>Each round has a drainer and a producer. The drainer finds its queue empty, and the producer's
 * whole offer runs between that check and the removal, so the queue leaves the map with the job in
 * it. Its twins drop a queue whatever it holds (a discard on purpose), or keep the queues with
 * {@code compute} and {@code computeIfPresent}, and must stay silent.
 */
@Tag("e2e")
class LostQueuedJobWeavingTest {

    private static final int THREADS = 2;
    private static final int ROUNDS = 10;

    private static AsyncFindings findings;

    private static final QueueMapBean RACED = new QueueMapBean();
    private static final AtomicInteger RACED_TICKETS = new AtomicInteger();
    private static final AtomicInteger LOST = new AtomicInteger();
    private static final QueueMapBean DISCARDED = new QueueMapBean();
    private static final AtomicInteger DISCARD_TICKETS = new AtomicInteger();
    private static final QueueMapBean ATOMIC = new QueueMapBean();
    private static final AtomicInteger ATOMIC_TICKETS = new AtomicInteger();

    private static final CyclicBarrier STEP = new CyclicBarrier(THREADS);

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
        findings = AsyncFindings.collect();
    }

    private static void step() {
        try {
            STEP.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (BrokenBarrierException | TimeoutException e) {
            throw new IllegalStateException("the other worker did not arrive", e);
        }
    }

    @AsyncTest(threads = THREADS, invocations = ROUNDS, detectAll = true)
    void offerLandsBetweenTheEmptinessCheckAndTheRemoval() {
        int ticket = RACED_TICKETS.getAndIncrement();
        String key = "queue-" + ticket / THREADS;
        if (ticket % THREADS == 0) {
            RACED.open(key);
            step();
            RACED.dropIfEmpty(key, () -> {
                step(); // seen empty: the producer offers
                step(); // and has read its queue back, still mapped
            });
            step();
        } else {
            String job = "job-" + ticket;
            step();     // the queue is open
            step();     // and the drainer has seen it empty
            RACED.offer(key, job);
            step();
            step();     // the queue is dropped
            if (!RACED.holds(key, job)) {
                LOST.incrementAndGet();
            }
        }
    }

    /** The same window, but the drainer drops the queue whatever it holds: nothing decided it was empty. */
    @AsyncTest(threads = THREADS, invocations = ROUNDS, detectAll = true)
    void aQueueDroppedWhateverItHoldsIsADiscard() {
        int ticket = DISCARD_TICKETS.getAndIncrement();
        String key = "discard-" + ticket / THREADS;
        if (ticket % THREADS == 0) {
            DISCARDED.open(key);
            step();
            DISCARDED.discard(key, () -> {
                step();
                step();
            });
            step();
        } else {
            step();
            step();
            DISCARDED.offer(key, "job-" + ticket);
            step();
            step();
        }
    }

    @AsyncTest(threads = THREADS, invocations = ROUNDS, detectAll = true)
    void offerAndDropUnderTheEntrysLock() {
        int ticket = ATOMIC_TICKETS.getAndIncrement();
        String key = "safe-" + ticket / THREADS;
        if (ticket % THREADS == 0) {
            ATOMIC.open(key);
            step();
            ATOMIC.dropIfEmptyAtomically(key);
            step();
        } else {
            step();
            ATOMIC.offerAtomically(key, "job-" + ticket);
            step();
        }
    }

    /** {@return the lost-member findings on queues whose key starts with {@code prefix}} */
    private static List<String> lostJobFindingsFor(String prefix) {
        return findings.violationsFrom("NonAtomicConcurrentMapUpdate").stream()
                .flatMap(v -> String.valueOf(v.attributes().get("report")).lines())
                .filter(line -> line.contains("under key '" + prefix) && line.contains("member(s) lost"))
                .toList();
    }

    @AfterAll
    static void bothDirectionsHold() {
        try {
            assertEquals(ROUNDS, LOST.get(), "every raced round loses its job, or the fixture no longer "
                    + "reproduces the race");
            List<String> raced = lostJobFindingsFor("queue-");
            assertEquals(ROUNDS, raced.size(),
                    "QueueMapBean.dropIfEmpty saw each queue empty and then removed it with remove(key, "
                            + "queue) while a job was offered and read back in between, so each of the "
                            + ROUNDS + " queues lost its job (#2115). A queue with no finding means the woven "
                            + "isEmpty did not reach NonAtomicConcurrentMapUpdateDetector. Findings were: "
                            + findings.violations());
            for (String finding : raced) {
                assertTrue(finding.contains(": 1 member(s) lost ('job-"), finding);
            }
            assertTrue(lostJobFindingsFor("discard-").isEmpty(),
                    "a queue dropped without an emptiness check is a discard on purpose; a finding here "
                            + "is a false positive. Findings were: " + findings.violations());
            assertTrue(lostJobFindingsFor("safe-").isEmpty(),
                    "compute and computeIfPresent offer and drop under the entry's lock; a finding here "
                            + "is a false positive on the fix. Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
