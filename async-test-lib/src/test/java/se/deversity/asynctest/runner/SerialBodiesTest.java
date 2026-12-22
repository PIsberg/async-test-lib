package se.deversity.asynctest.runner;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestRunner;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code -Dasynctest.serialBodies=true} runs the same bodies one at a time, so a failure that goes away
 * under it needs two bodies to overlap, and one that stays does not (#1708).
 */
class SerialBodiesTest {

    private static final int THREADS = 4;
    private static final int ROUNDS = 5;

    @AfterEach
    void optOut() {
        System.clearProperty(SerialBodies.PROPERTY);
    }

    private static AsyncTestConfig.Builder config() {
        return AsyncTestConfig.builder().threads(THREADS).invocations(ROUNDS).licenseMockMode(true);
    }

    /** What the run printed on stderr, and what it threw, as text. */
    private static String stderrOf(AsyncTestConfig config, AsyncTestRunner.Body body) {
        PrintStream real = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        String thrown = "";
        try {
            AsyncTestRunner.run(config, body);
        } catch (Throwable failure) {
            thrown = String.valueOf(failure.getMessage());
        } finally {
            System.setErr(real);
        }
        return captured.toString(StandardCharsets.UTF_8) + "\nTHROWN " + thrown;
    }

    /** Fails when two bodies are ever inside it at once; the workers meet, so without the option they are. */
    private static AsyncTestRunner.Body failsWhenOverlapped(AtomicInteger bodies) {
        AtomicInteger inside = new AtomicInteger();
        return () -> {
            bodies.incrementAndGet();
            int now = inside.incrementAndGet();
            Thread.sleep(20);
            inside.decrementAndGet();
            assertEquals(1, now, "two bodies overlapped");
        };
    }

    @Test
    void aFailureThatNeedsOverlapIsGoneWhenTheBodiesRunOneAtATime() throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        String normal = stderrOf(config().build(), failsWhenOverlapped(bodies));
        assertTrue(normal.contains("two bodies overlapped"), normal);
        assertTrue(normal.contains("-D" + SerialBodies.PROPERTY + "=true"), "the failure names the control run: " + normal);

        System.setProperty(SerialBodies.PROPERTY, "true");
        bodies.set(0);
        String serial = stderrOf(config().build(), failsWhenOverlapped(bodies));
        assertFalse(serial.contains("two bodies overlapped"), serial);
        assertEquals(THREADS * ROUNDS, bodies.get(), "every body still runs, so an exact count still holds");
        assertTrue(serial.contains("All 20 bodies passed one at a time"), serial);
    }

    @Test
    void aFailureThatStaysIsSaidToNeedNoOverlap() {
        System.setProperty(SerialBodies.PROPERTY, "true");
        String serial = stderrOf(config().build(), () -> {
            throw new IllegalStateException("always");
        });
        assertTrue(serial.contains("always"), serial);
        assertTrue(serial.contains("failed with its bodies run one at a time"), serial);
        assertFalse(serial.contains("Rerun with -D" + SerialBodies.PROPERTY), "it is that rerun: " + serial);
    }

    @Test
    void aBodyThatWaitsForAnotherTimesOutAndTheMessageSaysWhy() {
        System.setProperty(SerialBodies.PROPERTY, "true");
        CountDownLatch everyone = new CountDownLatch(THREADS);
        AssertionError timeout = assertThrows(AssertionError.class, () -> AsyncTestRunner.run(
                config().invocations(1).timeoutMs(500).build(), () -> {
                    everyone.countDown();
                    everyone.await();
                }));
        assertTrue(timeout.getMessage().contains(SerialBodies.PROPERTY), timeout.getMessage());
        for (Throwable workerFailure : timeout.getSuppressed()) {
            assertFalse(String.valueOf(workerFailure).contains("lockInterruptibly")
                    || java.util.Arrays.stream(workerFailure.getStackTrace())
                            .anyMatch(frame -> frame.getClassName().equals(SerialBodies.class.getName())),
                    "a worker cancelled while it waited for its turn is no failure of the test: " + workerFailure);
        }
    }

    @Test
    void theAgentIsNamedOnlyWhereItIsAttached() {
        String without = SerialBodies.failedLine(null, THREADS, null);
        String with = SerialBodies.failedLine(null, THREADS, "fields=true");
        assertFalse(without.contains("agent"), without);
        // -Dasynctest.agent=off does nothing to an agent the command line attached
        assertTrue(with.contains("-javaagent:") && with.contains("-Dasynctest.agent=off"), with);
    }

    @Test
    void aFailureInALaterRoundPromisesNoControlledReplay() {
        System.setProperty(SerialBodies.PROPERTY, "true");
        AtomicInteger bodies = new AtomicInteger();
        String failed = stderrOf(config().controlledSchedule(true).build(), () -> {
            if (bodies.incrementAndGet() > THREADS) {
                throw new IllegalStateException("second round");
            }
        });
        assertTrue(failed.contains("second round") && failed.contains("runSeed="), failed);
        assertFalse(failed.contains("controlledSchedule = true) to replay the run"), "no schedule ran: " + failed);
    }

    @Test
    void aRunTheGateFailsDoesNotSayItsBodiesPassed() {
        System.setProperty(SerialBodies.PROPERTY, "true");
        String failed = stderrOf(config().threads(2).invocations(1).detectLockLeaks(true)
                .failOn(se.deversity.asynctest.FailOn.LOW).build(), () -> {
            java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
            lock.lock();
            se.deversity.asynctest.AsyncTestContext.lockLeakDetector().recordLockAcquired(lock, "leaked");
        });
        assertTrue(failed.contains("leaked"), failed);
        assertFalse(failed.contains("bodies passed one at a time"), failed);
    }

    @Test
    void aReplayedProbePrintsNoLineOfItsOwn() {
        System.setProperty(SerialBodies.PROPERTY, "true");
        String probe = stderrOf(config().invocations(1).controlledSchedule(true).replaySeed(7L).build(), () -> { });
        assertFalse(probe.contains(SerialBodies.PROPERTY), "enumeration makes thousands of these: " + probe);
    }

    @Test
    void aControlledScheduleGivesWayToTheSerialOrder() {
        System.setProperty(SerialBodies.PROPERTY, "true");
        AtomicInteger bodies = new AtomicInteger();
        String serial = stderrOf(config().controlledSchedule(true).build(), failsWhenOverlapped(bodies));
        assertTrue(serial.contains("All 20 bodies passed one at a time"), serial);
        assertFalse(serial.contains("completed under controlledSchedule"), "no seed decided this order: " + serial);
    }

    @Test
    void oneThreadHasNothingToRunOneAtATime() {
        String failed = stderrOf(config().threads(1).build(), () -> {
            throw new IllegalStateException("alone");
        });
        assertTrue(failed.contains("alone"), failed);
        assertFalse(failed.contains(SerialBodies.PROPERTY), failed);
    }
}
