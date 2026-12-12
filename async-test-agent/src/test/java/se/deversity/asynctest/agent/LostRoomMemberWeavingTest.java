package se.deversity.asynctest.agent;

import com.example.agentfixture.RoomMapBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A member lost when another thread unlinks the live set holding it (#1955), found through the real
 * weaver in code that records nothing.
 *
 * <p>Each round has a leaver and a joiner. The leaver joins and leaves, and its
 * {@code remove(room, empty)} lets the joiner's whole join run after comparing the set with an empty
 * one and before unlinking it: the joiner reads the set, adds, and reads the room back, still
 * mapped. The room is then dropped with the joiner in it. Its twin does
 * the same with {@code compute} and {@code computeIfPresent} and must stay silent.
 */
@Tag("e2e")
class LostRoomMemberWeavingTest {

    private static final int THREADS = 2;

    private static AsyncFindings findings;

    private static final RoomMapBean RACED = new RoomMapBean();
    private static final RoomMapBean ATOMIC = new RoomMapBean();
    private static final RoomMapBean LATE = new RoomMapBean();
    private static final AtomicInteger LATE_TICKETS = new AtomicInteger();
    private static final AtomicInteger LATE_LOST = new AtomicInteger();
    private static final AtomicInteger RACED_TICKETS = new AtomicInteger();
    private static final AtomicInteger ATOMIC_TICKETS = new AtomicInteger();
    private static final AtomicInteger LOST = new AtomicInteger();
    private static final RoomMapBean UNCHECKED = new RoomMapBean();
    private static final AtomicInteger UNCHECKED_TICKETS = new AtomicInteger();
    private static final AtomicInteger UNCHECKED_LOST = new AtomicInteger();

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

    @AsyncTest(threads = THREADS, invocations = 10, detectAll = true)
    void joinLandsBetweenTheEmptinessCheckAndTheRemoval() {
        int ticket = RACED_TICKETS.getAndIncrement();
        String room = "room-" + ticket / THREADS;
        if (ticket % THREADS == 0) {
            RACED.join(room, "leaver");
            step();
            RACED.leave(room, "leaver", () -> {
                step(); // compared empty: the joiner starts its join
                step(); // and has read the room back, still mapped
            });
            step();
        } else {
            step();     // the leaver is in the room
            step();     // and its removal has compared the set with an empty one
            String joiner = "joiner-" + ticket;
            RACED.join(room, joiner);
            step();
            step();     // the room is dropped
            if (!RACED.member(room, joiner)) {
                LOST.incrementAndGet();
            }
        }
    }

    /**
     * The same removal, but the joiner reads the room back only after it was dropped: it finds the
     * room gone, retries into a new set and stays a member, so nothing is lost.
     */
    @AsyncTest(threads = THREADS, invocations = 10, detectAll = true)
    void joinReadsBackAfterTheRemoval() {
        int ticket = LATE_TICKETS.getAndIncrement();
        String room = "late-" + ticket / THREADS;
        if (ticket % THREADS == 0) {
            LATE.join(room, "leaver");
            step();
            LATE.leave(room, "leaver", () -> {
                step(); // compared empty: the joiner adds
                step(); // and has added, not yet read back
            });
            step();     // the room is dropped
        } else {
            step();
            step();
            String joiner = "joiner-" + ticket;
            AtomicBoolean first = new AtomicBoolean(true);
            LATE.join(room, joiner, () -> {
                if (first.getAndSet(false)) {
                    step(); // added
                    step(); // the room is dropped; the read-back finds it gone and retries
                }
            });
            if (!LATE.member(room, joiner)) {
                LATE_LOST.incrementAndGet();
            }
        }
    }

    /**
     * The same removal, but the joiner never reads the room back (#2101): its add lands after the
     * comparison, the room is dropped with it, and nothing looks again.
     */
    @AsyncTest(threads = THREADS, invocations = 10, detectAll = true)
    void joinWithNoRecheckLandsBetweenTheEmptinessCheckAndTheRemoval() {
        int ticket = UNCHECKED_TICKETS.getAndIncrement();
        String room = "unchecked-" + ticket / THREADS;
        if (ticket % THREADS == 0) {
            UNCHECKED.join(room, "leaver");
            step();
            UNCHECKED.leave(room, "leaver", () -> {
                step(); // compared empty: the joiner adds
                step(); // and has added
            });
            step();     // the room is dropped
            // Checked here, not by the joiner: a read of the room by the joiner is the recheck
            // whose absence this case is about.
            if (!UNCHECKED.member(room, "joiner-" + (ticket + 1))) {
                UNCHECKED_LOST.incrementAndGet();
            }
        } else {
            step();
            step();
            UNCHECKED.joinWithoutRecheck(room, "joiner-" + ticket);
            step();
            step();
        }
    }

    @AsyncTest(threads = THREADS, invocations = 10, detectAll = true)
    void joinAndLeaveUnderTheEntrysLock() {
        int ticket = ATOMIC_TICKETS.getAndIncrement();
        String room = "safe-" + ticket / THREADS;
        if (ticket % THREADS == 0) {
            ATOMIC.joinAtomically(room, "leaver");
            step();
            ATOMIC.leaveAtomically(room, "leaver");
            step();
        } else {
            step();
            ATOMIC.joinAtomically(room, "joiner-" + ticket);
            step();
        }
    }

    /** {@return the lost-member findings on rooms whose name starts with {@code roomPrefix}} */
    private static List<String> lostMemberFindingsFor(String roomPrefix) {
        return findings.violationsFrom("NonAtomicConcurrentMapUpdate").stream()
                .flatMap(v -> String.valueOf(v.attributes().get("report")).lines())
                .filter(line -> line.contains("under key '" + roomPrefix) && line.contains("member(s) lost"))
                .toList();
    }

    @AfterAll
    static void bothDirectionsHold() {
        try {
            assertEquals(10, LOST.get(), "every raced round loses its joiner, or the fixture "
                    + "no longer reproduces netty-socketio's race");
            List<String> raced = lostMemberFindingsFor("room-");
            assertEquals(10, raced.size(),
                    "RoomMapBean.join added to the live set and read the room back before leave "
                            + "dropped it with remove(room, emptySet()), so each of the 10 rooms lost its "
                            + "joiner. A room with no finding means the woven get, add or conditional "
                            + "remove did not reach NonAtomicConcurrentMapUpdateDetector. Findings were: "
                            + findings.violations());
            for (String finding : raced) {
                assertTrue(finding.contains(": 1 member(s) lost ('joiner-"), finding);
            }
            assertEquals(10, UNCHECKED_LOST.get(), "every unchecked round loses its joiner");
            List<String> unchecked = lostMemberFindingsFor("unchecked-");
            assertEquals(10, unchecked.size(),
                    "each of the 10 rooms dropped a joiner that never read the room back (#2101). "
                            + "Findings were: " + findings.violations());
            for (String finding : unchecked) {
                assertTrue(finding.contains(": 1 member(s) lost unless rechecked ('joiner-"), finding);
            }
            assertEquals(0, LATE_LOST.get(), "the late joiner retries and stays a member");
            assertTrue(lostMemberFindingsFor("late-").isEmpty(),
                    "the joiner read the room back after it was dropped and retried, so nothing was "
                            + "lost; a finding here is a false positive. Findings were: "
                            + findings.violations());
            assertTrue(lostMemberFindingsFor("safe-").isEmpty(),
                    "compute and computeIfPresent add and drop under the entry's lock; a finding "
                            + "here is a false positive on the fix. Findings were: "
                            + findings.violations());
        } finally {
            findings.close();
        }
    }
}
