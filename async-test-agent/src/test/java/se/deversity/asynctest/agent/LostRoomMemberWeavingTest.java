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
    private static final AtomicInteger RACED_TICKETS = new AtomicInteger();
    private static final AtomicInteger ATOMIC_TICKETS = new AtomicInteger();
    private static final AtomicInteger LOST = new AtomicInteger();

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

    private static boolean lostMemberReportedFor(String roomPrefix) {
        return findings.violationsFrom("NonAtomicConcurrentMapUpdate").stream()
                .map(v -> String.valueOf(v.attributes().get("report")))
                .anyMatch(report -> report.contains("under key '" + roomPrefix)
                        && report.contains("member(s) lost"));
    }

    @AfterAll
    static void bothDirectionsHold() {
        try {
            assertEquals(10, LOST.get(), "every raced round loses its joiner, or the fixture "
                    + "no longer reproduces netty-socketio's race");
            assertTrue(lostMemberReportedFor("room-"),
                    "RoomMapBean.join added to the live set and read the room back before leave "
                            + "dropped it with remove(room, emptySet()), so each joiner is in a set the "
                            + "map no longer holds. Nothing was reported, so the woven get, add or "
                            + "conditional remove never reached NonAtomicConcurrentMapUpdateDetector. "
                            + "Findings were: " + findings.violations());
            assertFalse(lostMemberReportedFor("safe-"),
                    "compute and computeIfPresent add and drop under the entry's lock; a finding "
                            + "here is a false positive on the fix. Findings were: "
                            + findings.violations());
        } finally {
            findings.close();
        }
    }
}
