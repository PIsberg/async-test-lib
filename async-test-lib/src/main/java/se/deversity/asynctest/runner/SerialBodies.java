package se.deversity.asynctest.runner;

import java.util.concurrent.locks.ReentrantLock;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.diagnostics.HappensBefore;

/**
 * The control run of a failure (#1708): {@code -Dasynctest.serialBodies=true} runs the same bodies on
 * the same workers in the same rounds, one body at a time. A failure that goes away needs two bodies
 * to overlap; one that stays does not, and is an ordinary bug, or one inside a single body.
 *
 * <p>A run of its own rather than a replay after the failure: the failed run leaves its state behind in
 * the test's fields and statics, and a replay that trips over it would say "fails alone too" about a
 * race. The bodies are serialised rather than the threads reduced to one, so a check that counts bodies,
 * per round or per run, still holds. A controlled schedule, perturbation and injected interrupts are
 * left out: each exists to vary an overlap that is not there.
 */
final class SerialBodies {

    /** System property that asks for the control run. */
    static final String PROPERTY = "asynctest.serialBodies";

    /** Fair, so the workers of a round take their turns in the order they arrived. */
    private final ReentrantLock turn = new ReentrantLock(true);

    private SerialBodies() {
    }

    /** {@return the order of a run that was asked to run its bodies one at a time, or {@code null}} */
    static @Nullable SerialBodies ifRequested() {
        return Boolean.getBoolean(PROPERTY) ? new SerialBodies() : null;
    }

    /**
     * Waits for the calling worker's turn. The detectors' model gets the edge too, since it follows no
     * lock on its own: the body before happens before this one.
     *
     * @throws InterruptedException if the round ends first
     */
    void enter() throws InterruptedException {
        turn.lockInterruptibly();
        HappensBefore.acquire(turn);
    }

    /** Gives the turn to the next worker; called once per {@link #enter} that returned. */
    void leave() {
        HappensBefore.release(turn);
        turn.unlock();
    }

    /**
     * {@return the line a run whose body failed prints: how to tell a race from an ordinary bug, or what
     * the control run found} {@code null} for one worker, which has nobody to overlap with.
     *
     * @param agentArguments the arguments the agent attached with, or {@code null} when it did not
     */
    static @Nullable String failedLine(@Nullable SerialBodies serial, int threads, @Nullable String agentArguments) {
        if (serial != null) {
            return "[AsyncTest] This run failed with its bodies run one at a time (-D" + PROPERTY + "=true), so no two"
                    + " of them have to overlap for it. What is left: a bug one body shows alone, state an earlier body"
                    + " left behind, threads a body started itself, or a body that waits for another and gave up.";
        }
        return threads == 1 ? null
                : "[AsyncTest] Is it a race? Rerun with -D" + PROPERTY + "=true, which runs the same bodies one at a"
                        + " time: a failure that goes away each time points to an overlap."
                        + (agentArguments == null ? "" : " To rule out the agent's weaving, rerun without it: take its"
                                + " -javaagent: off the test JVM, or pass -Dasynctest.agent=off where the runner"
                                + " attached it.");
    }

    /**
     * {@return the line a completed control run prints, a pass that must not be read as a clean run, or
     * {@code null} for one that replays a single controlled round} Enumerating scenarios makes up to
     * 20,000 of those, one per scenario and schedule.
     */
    static @Nullable String passedLine(@Nullable SerialBodies serial, AsyncTestConfig config, String testName,
                                       int threads) {
        if (serial == null || (config.controlledSchedule && config.replaySeed != 0L && config.invocations == 1)) {
            return null;
        }
        return "[AsyncTest] All " + (long) threads * config.invocations + " bodies passed one at a time (-D" + PROPERTY
                + "=true) in " + testName + ". No two overlapped, so this alone says nothing about concurrency; a body"
                + " that keeps failing without the property points to an overlap"
                + (config.injectInterrupts ? ", or to the interrupts this run did not inject." : ".");
    }

    /** {@return what a timeout says about the option, or "" when it is off} */
    static String timeoutNote(@Nullable SerialBodies serial, int threads) {
        return serial == null ? "" : " The bodies ran one at a time (-D" + PROPERTY + "=true): one that waits for"
                + " another worker cannot finish, and " + threads + " bodies take turns within one timeoutMs.";
    }
}
