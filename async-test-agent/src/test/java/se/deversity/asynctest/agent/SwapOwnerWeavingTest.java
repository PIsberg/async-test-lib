package se.deversity.asynctest.agent;

import com.example.agentfixture.SwapOwnerBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.function.Executable;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Whoever raises a drain loop's counter from zero has what the loop touches, also when a {@code VarHandle} reaches the counter,
 * and the second of two threads, which finds the flag set, has what the first brought (#2292). What is touched after the loop,
 * or by the first, is a race.
 */
@Tag("e2e")
class SwapOwnerWeavingTest {

    private static final int ROUNDS = 40;
    private static AsyncFindings findings;
    private static final SwapOwnerBean CODE = new SwapOwnerBean();
    private static final SwapOwnerBean.Meeting[] MEETINGS = new SwapOwnerBean.Meeting[ROUNDS];
    private static final AtomicInteger ARRIVALS = new AtomicInteger();
    private static final AtomicInteger HASTY_ARRIVALS = new AtomicInteger();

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
        Arrays.setAll(MEETINGS, i -> new SwapOwnerBean.Meeting());
        findings = AsyncFindings.collect();
    }

    @AsyncTest(threads = 8, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void aDrainLoop() {
        CODE.drain();
    }

    @AsyncTest(threads = 8, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void aDrainLoopWithOneSideEach() {
        CODE.drainWithOneSideEach();
    }

    @AsyncTest(threads = 8, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void aDrainLoopOnALong() {
        CODE.drainALong();
    }

    @AsyncTest(threads = 8, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void aCountAfterTheLoop() {
        CODE.drainAndCountTooLate();
    }

    @AsyncTest(threads = 2, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void theSecondOfTwo() {
        int arrival = ARRIVALS.getAndIncrement();
        int both = MEETINGS[arrival / 2].bring(arrival % 2 == 0);
        assertTrue(both == 0 || both == 3, "the second finds both halves, not " + both);
    }

    @AsyncTest(threads = 2, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void theFirstOfTwo() {
        int arrival = HASTY_ARRIVALS.getAndIncrement();
        MEETINGS[arrival / 2].bringAndLeave(arrival % 2 == 0);
    }

    @AfterAll
    static void verdict() {
        try {
            String found = findings.violationsFrom("AtomicityValidator").toString();
            List<Executable> checks = new ArrayList<>();
            for (String owned : List.of(".drainedCount", ".sidedCount", ".longCount", ".leftHalf", ".rightHalf")) {
                checks.add(() -> assertFalse(found.contains(owned), owned + " has one user at a time: " + found));
            }
            checks.add(() -> assertTrue(found.contains(".lateCount"), ".lateCount is touched after the loop: " + found));
            checks.add(() -> assertTrue(found.contains(".hastyLeft") || found.contains(".hastyRight"),
                    "the first reads the half that the second is bringing: " + found));
            assertAll(checks);
        } finally {
            findings.close();
        }
    }
}
