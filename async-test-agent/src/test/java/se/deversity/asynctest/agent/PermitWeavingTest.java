package se.deversity.asynctest.agent;

import com.example.agentfixture.PermitBean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.function.Executable;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whoever takes the one permit of a counter comes after the one that gave it back (#2292). Two that have a permit at once, or that
 * a budget let in, do not.
 */
@Tag("e2e")
class PermitWeavingTest {

    private static final int ROUNDS = 40;
    private static AsyncFindings findings;
    private static final PermitBean CODE = new PermitBean();

    @BeforeAll
    static void attach() {
        HandedOverTasksWeavingTest.attachWithFieldAndCollectionWeaving();
        findings = AsyncFindings.collect();
    }

    @AsyncTest(threads = 8, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void spinning() {
        CODE.spin();
    }

    @AsyncTest(threads = 8, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void tryingOnce() {
        CODE.tryOnce();
    }

    @AsyncTest(threads = 8, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void askingBefore() {
        CODE.askBefore();
    }

    @AsyncTest(threads = 8, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void tryingALong() {
        CODE.tryLong();
    }

    @AsyncTest(threads = 8, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void tryingAField() {
        CODE.tryField();
    }

    @AsyncTest(threads = 8, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void twoAtATime() {
        CODE.twoAtATime();
    }

    @AsyncTest(threads = 8, invocations = ROUNDS, detectAll = true, useVirtualThreads = false, timeoutMs = 60_000)
    void withinABudget() {
        CODE.withinABudget();
    }

    @AfterAll
    static void verdict() {
        try {
            String found = findings.violationsFrom("AtomicityValidator").toString();
            List<Executable> checks = new ArrayList<>();
            for (String owned : List.of(".spinCount", ".tryCount", ".beforeCount", ".longCount", ".fieldCount")) {
                checks.add(() -> assertFalse(found.contains(owned), owned + " is written by whoever has the permit: " + found));
            }
            for (String shared : List.of(".sharedByTwo", ".spent")) {
                checks.add(() -> assertTrue(found.contains(shared), shared + " has several writers at a time: " + found));
            }
            assertAll(checks);
        } finally {
            findings.close();
        }
    }
}
