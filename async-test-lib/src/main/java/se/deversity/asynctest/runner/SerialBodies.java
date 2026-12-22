package se.deversity.asynctest.runner;

import java.util.concurrent.locks.ReentrantLock;

import org.jspecify.annotations.Nullable;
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

    /** {@return the line a failed run prints: how to tell a race from an ordinary bug, or the answer} */
    static @Nullable String failedLine(@Nullable SerialBodies serial, int threads) {
        if (serial != null) {
            return "[AsyncTest] This run failed with its bodies run one at a time (-D" + PROPERTY + "=true), so the"
                    + " failure does not need two bodies to overlap. What is left is a bug one body shows alone,"
                    + " state an earlier body left behind, or threads a body started itself.";
        }
        return threads == 1 ? null
                : "[AsyncTest] Is it a race? Rerun with -D" + PROPERTY + "=true, which runs the same bodies one at a"
                        + " time: a failure that goes away needs them to overlap. -Dasynctest.agent=off rules out the"
                        + " agent's weaving the same way.";
    }

    /** {@return the line a completed control run prints: a pass that must not be read as a clean run} */
    static String passedLine(String testName, long bodies) {
        return "[AsyncTest] All " + bodies + " bodies passed one at a time (-D" + PROPERTY + "=true) in " + testName
                + ". No two overlapped, so this says nothing about concurrency by itself; if the test fails without"
                + " the property, the failure needs overlapping bodies.";
    }

    /** {@return what a timeout says about the option, or "" when it is off} */
    static String timeoutNote(@Nullable SerialBodies serial, int threads) {
        return serial == null ? "" : " The bodies ran one at a time (-D" + PROPERTY + "=true): one that waits for"
                + " another worker cannot finish, and " + threads + " bodies take turns within one timeoutMs.";
    }
}
