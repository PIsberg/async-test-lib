package se.deversity.asynctest.runner;

/**
 * Whether another run was in progress at some moment of this one (#1385).
 *
 * <p>A deadlock is visible JVM-wide, and a run can tell its own only by its threads. A thread the
 * body starts is known to the run only with the agent, so a cycle with no known member is still the
 * run's when nothing else ran beside it, and someone else's otherwise. This is that "nothing else".
 *
 * <p>{@link #enter()} and {@link #exit()} pair in a {@code finally}, like
 * {@code BodyThreadFailures}. The answer is frozen at {@link #exit()}, because a passing run is
 * analysed after it, and a run that starts later did not overlap this one.
 */
final class RunOverlap {

    private static final Object LOCK = new Object();

    /** Runs between enter and exit. Guarded by LOCK. */
    private static int inProgress;

    /** Runs ever entered. Guarded by LOCK; mirrored in {@link #enteredNow} for lock-free reads. */
    private static long entered;

    /** {@link #entered} as last written under LOCK, for {@link #overlappedNow()} on the telemetry drain thread. */
    private static volatile long enteredNow;

    private final boolean othersInProgressAtEntry;
    private final long enteredAs;
    // Volatile for overlappedNow(), which reads them without LOCK; written under it, overlappedAtExit first.
    private volatile boolean exited;
    private volatile boolean overlappedAtExit;

    private RunOverlap(boolean othersInProgressAtEntry, long enteredAs) {
        this.othersInProgressAtEntry = othersInProgressAtEntry;
        this.enteredAs = enteredAs;
    }

    /** {@return a run that has just started; pair with {@link #exit()} in a {@code finally}} */
    static RunOverlap enter() {
        synchronized (LOCK) {
            boolean others = inProgress > 0;
            inProgress++;
            entered++;
            enteredNow = entered;
            return new RunOverlap(others, entered);
        }
    }

    /**
     * {@return whether another run was in progress at some moment between {@link #enter()} and now,
     * or {@link #exit()} once that has been called}
     */
    boolean overlapped() {
        synchronized (LOCK) {
            return exited ? overlappedAtExit : overlappedSoFar();
        }
    }

    /** Ends this run. A second call does nothing. */
    void exit() {
        synchronized (LOCK) {
            if (exited) {
                return;
            }
            overlappedAtExit = overlappedSoFar();
            exited = true;
            left();
        }
    }

    /** {@return whether a run was in progress at entry or has entered since} Called under LOCK. */
    private boolean overlappedSoFar() {
        return othersInProgressAtEntry || entered != enteredAs;
    }

    /** One run fewer in progress. Called under LOCK. */
    private static void left() {
        inProgress--;
    }

    /**
     * {@link #overlapped()} without the lock, for the telemetry drain thread (#2096): once true it
     * stays true, and after {@link #exit()} it is the frozen answer, so events drained after this run
     * exited, or published while another run overlapped it, never read as a lone run's.
     *
     * @return whether another run was in progress at some moment of this one so far
     */
    boolean overlappedNow() {
        if (exited) {
            return overlappedAtExit;
        }
        return othersInProgressAtEntry || enteredNow != enteredAs;
    }
}
