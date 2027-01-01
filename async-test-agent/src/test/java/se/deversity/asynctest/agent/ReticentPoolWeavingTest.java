package se.deversity.asynctest.agent;

import com.example.agentfixture.ReticentPoolBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The hooks and the detectors they feed ask a pool of the program's own for nothing it has a getter of its own for (#2295): one
 * that throws made a correct {@code execute} throw, and one that answers with a copy of the queue hid the task a
 * {@code remove} was after.
 */
@Tag("e2e")
class ReticentPoolWeavingTest {

    private static AsyncFindings findings;
    private static final ReticentPoolBean CODE = new ReticentPoolBean();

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

    @AsyncTest(threads = 2, invocations = 4, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void aPoolThatHidesItsPartsRunsWhatItIsGiven() throws Exception {
        assertEquals(5, CODE.runsTasks());
    }

    @AsyncTest(threads = 2, invocations = 4, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void aFullOneRefusesAsItsHandlerSays() throws Exception {
        // Each queued task is removed again; the last one ran in the caller, was handled, or was refused. A discarded one is neither.
        assertEquals(7, CODE.refusesTasks());
    }

    @AsyncTest(threads = 1, invocations = 8, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void aRaceBetweenTwoOfItsTasks() throws Exception {
        CODE.racesInTheReticentPool();
    }

    @AsyncTest(threads = 1, invocations = 8, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void theSameRaceInAPoolThatAnswers() throws Exception {
        CODE.racesInTheOpenPool();
    }

    @AfterAll
    static void verdict() {
        try {
            String found = findings.violationsFrom("AtomicityValidator").toString();
            assertAll(
                    () -> assertEquals(List.of(), ReticentPoolBean.ASKED.stream().distinct().toList(), "who asked the pool"),
                    () -> assertTrue(found.contains(".inOpenPool"), "a race between two tasks of a pool: " + found),
                    () -> assertTrue(found.contains(".inReticentPool"), "its tasks are followed like any other's: " + found));
        } finally {
            findings.close();
        }
    }
}
