package se.deversity.asynctest.runner;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.telemetry.TelemetryRegistry;
import se.deversity.asynctest.telemetry.WovenCode;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * The rounds a run adds with the agent's code out of the classes ({@code uninstrumentedRounds}, #2334).
 *
 * <p>Woven code is slower, and a race that needs two threads within a few instructions of each other can stop happening
 * under it. The run then passes, with nothing for a detector to report either when the race is only visible to the
 * test's own checks. These rounds run the bytes the classes came with. Nothing watches them, so only the body's checks
 * can fail there.
 *
 * <p>The classes belong to the whole JVM, so these rounds run while no other run is in progress: every run holds
 * {@link #CODE_IN_USE}, shared for its watched rounds and alone for these.
 */
final class UninstrumentedRounds {

    private static final Logger log = LoggerFactory.getLogger(UninstrumentedRounds.class);

    /** Fair, so rounds that wait for the other runs to end are not passed by new ones for good. */
    private static final ReentrantReadWriteLock CODE_IN_USE = new ReentrantReadWriteLock(true);

    private UninstrumentedRounds() {
    }

    /**
     * One pass over some of a run's rounds.
     *
     * @param first   the number of its first round
     * @param rounds  how many rounds it makes
     * @param watched whether the detectors see them, which needs the agent's code
     */
    record Pass(int first, int rounds, boolean watched) {
    }

    /** Makes one pass, and throws what fails it. */
    @FunctionalInterface
    interface Runner {
        void run(Pass pass) throws Throwable;
    }

    /**
     * Makes the watched pass, and after one that found nothing to fail the test for, the uninstrumented one.
     */
    static void after(AsyncTestConfig config, String testName, Runner runner) throws Throwable {
        Pass watched = new Pass(0, config.invocations, true);
        // Started by another run on this thread, from a listener or a per-invocation hook: that one holds the classes
        // as it needs them, and to wait for it here would be to wait for ourselves.
        if (CODE_IN_USE.getReadHoldCount() > 0 || CODE_IN_USE.isWriteLockedByCurrentThread()) {
            runner.run(watched);
            skipped(config, testName, false, "another run on this thread is still in progress");
            return;
        }
        CODE_IN_USE.readLock().lockInterruptibly();
        try {
            runner.run(watched);
        } finally {
            CODE_IN_USE.readLock().unlock();
        }
        if (config.uninstrumentedRounds == 0) {
            return;
        }
        // As long as the run itself may take: what is still in progress then is more than a run about to end.
        long waitMs = ConcurrencyRunner.scaledTimeoutMs(config.timeoutMs, ConcurrencyRunner.resolveTimeoutMultiplier());
        if (SerialBodies.ifRequested() != null) {
            skipped(config, testName, false, "the bodies run one at a time, so there is no race to catch");
        } else if (codeStaysIn(TelemetryRegistry.agentArguments() != null, WovenCode.canBeTakenOut())) {
            skipped(config, testName, true, "the attached agent cannot take its code out of loaded classes");
        } else if (!CODE_IN_USE.writeLock().tryLock(waitMs, TimeUnit.MILLISECONDS)) {
            skipped(config, testName, true, "other runs were still in progress after " + waitMs + " ms");
        } else {
            try {
                withoutTheCode(config, testName, runner);
            } finally {
                CODE_IN_USE.writeLock().unlock();
            }
        }
    }

    /** {@return whether these rounds would run woven code after all}, with an older agent or a JVM that cannot retransform */
    static boolean codeStaysIn(boolean agentAttached, boolean canBeTakenOut) {
        return agentAttached && !canBeTakenOut;
    }

    private static void withoutTheCode(AsyncTestConfig config, String testName, Runner runner) throws Throwable {
        long start = System.nanoTime();
        int classes = WovenCode.takeOut();
        log.debug("runner.uninstrumented.start test={} rounds={} classes={} takeOutMs={}", testName,
                config.uninstrumentedRounds, classes, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        try {
            runner.run(new Pass(config.invocations, config.uninstrumentedRounds, false));
        } catch (Throwable failure) { // NOPMD AvoidCatchingThrowable - rethrown; caught to say which rounds failed
            RunReporter.printLine(failedLine(config, testName, classes));
            throw failure;
        } finally {
            WovenCode.putBack();
        }
    }

    /** {@return what a failure in these rounds means, for the reader who looks for the finding that goes with it} */
    static String failedLine(AsyncTestConfig config, String testName, int classes) {
        return "[AsyncTest] " + testName + " failed in its " + config.uninstrumentedRounds
                + " uninstrumented rounds, after its " + config.invocations + " other rounds passed. No detector watched"
                + " these, so no finding goes with the failure."
                + (classes == 0 ? "" : " The agent's code was out of " + classes + " classes; it slows them down, which can"
                        + " keep a race from happening.");
    }

    private static void skipped(AsyncTestConfig config, String testName, boolean unexpected, String reason) {
        if (config.uninstrumentedRounds == 0) {
            return;
        }
        String event = "runner.uninstrumented.skipped test={} rounds={} reason=\"{}\"";
        if (unexpected) {
            log.warn(event, testName, config.uninstrumentedRounds, reason);
        } else {
            log.debug(event, testName, config.uninstrumentedRounds, reason);
        }
    }
}
