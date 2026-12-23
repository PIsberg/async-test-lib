package se.deversity.asynctest.diagnostics;

/**
 * What the steps of an atomic counter have shown it to be: a countdown, a reference count, a count up
 * to some N, or a gauge, which passes any value by the luck of one schedule ({@link
 * HappensBefore#raising}). A field that is no counter leaves it unused. Every mark is set once and never
 * cleared, so a race between two steps can only delay it.
 */
abstract class CounterKind {

    /** Whether the counter is a gauge, so no countdown and no reference count (#1445). */
    private volatile boolean raised;

    /** Whether the counter was lowered and something was left, before it was a gauge (#2266). */
    private volatile boolean lowered;

    /** Whether the counter was ever lowered, to zero too (#2266). */
    private volatile boolean fell;

    /** Whether the first step of the counter raised it from 1, a retain (#2266). */
    private volatile boolean references;

    /** The counter is about to move from {@code seen} to {@code next}, which differ. */
    final void moving(long seen, long next) {
        if (next < seen && !fell) {
            fell = true;
        }
        if (raised) {
            return;
        }
        if (next < seen) {
            if (next > 0L && !lowered) {
                lowered = true;
            }
        } else if (seen == 1L && !lowered) {
            references = true;
        } else if (seen <= 0L || !references) {
            raised = true;
        }
    }

    /** {@return whether the counter reaches zero by chance: it was raised, and not as a retain does} */
    final boolean isGauge() {
        return raised;
    }

    /** {@return whether nobody ever lowered the counter, so its Nth raise comes after N - 1 others} */
    final boolean onlyWentUp() {
        return !fell;
    }
}
