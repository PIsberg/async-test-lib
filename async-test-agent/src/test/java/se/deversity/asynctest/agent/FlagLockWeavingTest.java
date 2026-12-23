package se.deversity.asynctest.agent;

import com.example.agentfixture.FlagGuarded;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.diagnostics.HeldLocks;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * What a thread does between setting a flag it found clear and clearing it again, both under one lock, is
 * guarded by that flag, as in a hand-written pool (#2270). A flag that keeps nobody out guards nothing.
 */
@Tag("e2e")
class FlagLockWeavingTest {

    private static AsyncFindings findings;
    private static final FlagGuarded CODE = new FlagGuarded();
    private static final AtomicInteger CALLS = new AtomicInteger();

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

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void itemsOfAPool() throws InterruptedException {
        CODE.useAnItem();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void aPermit() throws InterruptedException {
        CODE.underAPermit();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void oneAtATime() {
        CODE.oneAtATime();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void anOwnedLock() throws InterruptedException {
        CODE.underAnOwnedLock();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void theLastVisitor() {
        CODE.asTheLastVisitor();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void anIndicator() {
        CODE.underAnIndicator();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void itemsOfAGrowingPool() {
        CODE.useAnItemOfAGrowingPool();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void aLookThatChangesNothing() {
        CODE.lookingAndGoingOn();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void aLookTooEarly() {
        CODE.lookingTooEarly();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void somebodySkipsTheFlag() {
        CODE.skippingTheFlag(CALLS.getAndIncrement() % 3 == 0);
    }

    @Test
    void onlyALookInTheSameHoldTakesTheFlag() {
        List<Boolean> guarded = new ArrayList<>();
        Runnable note = () -> guarded.add(HeldLocks.lockFingerprint(true) != 0L);
        CODE.enterEach(note, note);
        assertEquals(List.of(true, true, false, false, false), guarded);
    }

    @Test
    void whatAPoolAddsIsLentOnlyWhenItsFlagSaysSo() {
        List<Boolean> guarded = new ArrayList<>();
        Runnable note = () -> guarded.add(HeldLocks.lockFingerprint(true) != 0L);
        CODE.lendEach(note, note);
        List<Boolean> expected = new ArrayList<>(List.of(false));
        for (int i = 0; i < 6; i++) {
            expected.add(true);
            expected.add(false);
        }
        assertEquals(expected, guarded);
    }

    @AfterAll
    static void verdict() {
        try {
            String found = findings.violationsFrom("AtomicityValidator").toString();
            List<Executable> checks = new ArrayList<>();
            for (String raced : List.of(".indicatorCount", ".visitorCount", ".tooEarlyCount", ".skippedCount", ".goesOnCount")) {
                checks.add(() -> assertTrue(found.contains(raced), raced + " is guarded by no flag: " + found));
            }
            for (String guarded : List.of(".lentCount", ".permitCount", ".runCount", ".grownCount", ".ownedCount")) {
                checks.add(() -> assertFalse(found.contains(guarded), guarded + " has one user at a time: " + found));
            }
            String builders = findings.violationsFrom("StringBuilderDetector").toString();
            checks.add(() -> assertTrue("[]".equals(builders), "an item is lent to one thread: " + builders));
            assertAll(checks);
        } finally {
            findings.close();
        }
    }
}
