package se.deversity.asynctest.agent;

import com.example.agentfixture.OwnerWrittenBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.function.Executable;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A volatile field that only whoever has a hand-written lock writes loses no update, however many threads read it while they
 * wait (#2292). One that several write without a turn does. Nor does the number in which the owner of a reentrant lock counts
 * how often it entered, which it reads and then stores.
 */
@Tag("e2e")
class OwnerWrittenWeavingTest {

    private static final int ROUNDS = 40;
    private static AsyncFindings findings;
    private static final OwnerWrittenBean CODE = new OwnerWrittenBean();
    private static final AtomicInteger TURNS = new AtomicInteger();
    private static final AtomicInteger HAND_OVERS = new AtomicInteger();
    private static final AtomicInteger HANDSHAKES = new AtomicInteger();
    private static final AtomicInteger APPOINTMENTS = new AtomicInteger();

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

    @AsyncTest(threads = 8, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void aTicketLock() {
        CODE.ticketLock();
    }

    @AsyncTest(threads = 8, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void noTicket() {
        CODE.noTicket();
    }

    @AsyncTest(threads = 2, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void takingTurns() {
        CODE.takeTurns(TURNS.getAndIncrement() % 2);
    }

    @AsyncTest(threads = 2, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void handingOver() {
        CODE.handOver(HAND_OVERS.getAndIncrement() % 2 == 0);
    }

    @AsyncTest(threads = 2, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void shakingHands() {
        CODE.shakeHands(HANDSHAKES.getAndIncrement() % 2 == 0);
    }

    @AsyncTest(threads = 8, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void aBrokenLock() {
        CODE.brokenLock();
    }

    @AsyncTest(threads = 4, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void aBarrier() {
        CODE.barrier();
    }

    @AsyncTest(threads = 4, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void aBarrierOfOne() {
        CODE.barrierOfOne();
    }

    @AsyncTest(threads = 8, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void aReentrantLock() {
        CODE.reentrantLock();
    }

    @AsyncTest(threads = 8, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void aQueueLock() {
        CODE.queueLock();
    }

    @AsyncTest(threads = 8, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void aPlainOwner() {
        CODE.plainOwnerLock();
    }

    @AsyncTest(threads = 8, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void aCountOfEntriesThroughAHandle() {
        CODE.handledCountLock();
    }

    @AsyncTest(threads = 8, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void aCountOfVisitors() {
        CODE.countVisitor();
    }

    @AsyncTest(threads = 8, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void aGateClearedByAStore() {
        CODE.workOneAtATime();
    }

    @AsyncTest(threads = 8, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void aLockSteppedBackFrom() {
        CODE.stepBackLock();
    }

    @AsyncTest(threads = 8, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void aGateLeftTooEarly() {
        CODE.workAfterLettingGo();
    }

    @AsyncTest(threads = 8, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void aClaimOfWhatIsNotMine() {
        CODE.claimUnlessMine();
    }

    @AsyncTest(threads = 8, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void aClaimOfWhatIsNobodys() {
        CODE.claimWhenNobodys();
    }

    @AsyncTest(threads = 2, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void anOwnerNamedByAnother() {
        CODE.appoint(APPOINTMENTS.getAndIncrement() % 2 == 0);
    }

    @AfterAll
    static void verdict() {
        try {
            String found = findings.violationsFrom("AtomicityValidator").toString();
            List<Executable> checks = new ArrayList<>();
            for (String owned : List.of(".serving", ".ticketCount", ".turn", ".turnCount", ".full", ".slot", ".offered", ".parcel",
                    ".phase", ".phaseCount", ".owner", ".depth",
                    ".reentrantCount", ".locked", ".queueCount", ".holder", ".holderCount", ".enteredBy", ".workedCount",
                    ".insideCount")) {
                checks.add(() -> assertFalse(found.contains(owned), owned + " has one writer at a time: " + found));
            }
            for (String shared : List.of(".hastyServing", ".hastyPhase", ".busy", ".brokenCount", ".claimant", ".firstComer",
                    ".appointed", ".hastyCount")) {
                checks.add(() -> assertTrue(found.contains(shared), shared + " has several writers at a time: " + found));
            }
            String steps = findings.violationsFrom("AtomicNonAtomicUpdateDetector").toString();
            for (String owners : List.of("takeState", "giveBackState", "enterCounted", "leaveCounted")) {
                checks.add(() -> assertFalse(steps.contains(owners), owners + " steps a number that only the owner stores in: " + steps));
            }
            checks.add(() -> assertTrue(steps.contains("countVisitor"), "two may count on from the same number: " + steps));
            assertAll(checks);
        } finally {
            findings.close();
        }
    }
}
