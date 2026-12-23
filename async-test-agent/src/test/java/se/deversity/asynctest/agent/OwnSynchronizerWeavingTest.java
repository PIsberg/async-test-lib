package se.deversity.asynctest.agent;

import com.example.agentfixture.OwnSynchronizers;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A mutex written on {@code AbstractQueuedSynchronizer} guards what runs between its {@code acquire} and its
 * {@code release}, though it is no {@code Lock}; one that lets two threads in guards nothing (#2271).
 */
@Tag("e2e")
class OwnSynchronizerWeavingTest {

    private static AsyncFindings findings;
    private static final OwnSynchronizers CODE = new OwnSynchronizers();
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
    void aMutex() throws InterruptedException {
        CODE.underAMutex();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void aLongMutex() {
        CODE.underALongMutex();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void aTryLock() {
        CODE.underATryLock();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void askingAnother() {
        CODE.askingAnother();
    }

    /** One after the other, so that nothing but the lockset tells. */
    @AsyncTest(threads = 4, invocations = 20, detectAll = true, useVirtualThreads = false)
    void countingTooLate() throws InterruptedException {
        Thread.sleep(3L * (CALLS.getAndIncrement() % 4));
        CODE.countingTooLate();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void takenTwice() {
        CODE.takenTwice();
    }

    @AsyncTest(threads = 2, invocations = 40, detectAll = true, useVirtualThreads = false)
    void waitingInIt() throws InterruptedException {
        CODE.waitingInIt(CALLS.getAndIncrement() % 2 == 0);
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void twoAtATime() {
        CODE.twoAtATime();
    }

    @AfterAll
    static void verdict() {
        try {
            String found = findings.violationsFrom("AtomicityValidator").toString();
            assertAll(
                    () -> assertTrue(found.contains(".pairCount"), "two threads are in at once: " + found),
                    () -> assertTrue(found.contains(".tooLateCount"), "counted when it is free: " + found),
                    () -> assertFalse(found.contains(".askingCount"), "one at a time: " + found),
                    () -> assertFalse(found.contains(".mutexCount"), "one at a time: " + found),
                    () -> assertFalse(found.contains(".longMutexCount"), "one at a time: " + found),
                    () -> assertFalse(found.contains(".triedCount"), "tryLock takes it too: " + found),
                    () -> assertFalse(found.contains(".againCount"), "held until the last release: " + found),
                    () -> assertFalse(found.contains(".waitedCount"), "a wait gives it up and takes it: " + found));
        } finally {
            findings.close();
        }
    }
}
