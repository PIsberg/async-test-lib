package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;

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

    /** {@return what every step so far released} */
    abstract HappensBefore.@Nullable Stamp published();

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

    /**
     * The step one thread made last of any counter, until it compared the count: what the comparison may
     * be about. Read and written by that thread only.
     */
    static final class LastStep {

        /** The counter, or {@code null} once the count was compared. */
        private @Nullable CounterKind counter;

        /** Whether the step raised it. */
        private boolean up;

        /** What the step released, with what every earlier step had. */
        private HappensBefore.@Nullable Stamp released;

        private long from;

        private long to;

        /** The step in the woven code, or 0 for one no comparison can name. */
        private int site;

        /** What the step returned. */
        private long returned;

        /** Whether the step's value met the number it was compared with, and no jump has asked yet. */
        private boolean met;

        void moving(CounterKind moved, HappensBefore.@Nullable Stamp release, long seen, long next) {
            counter = moved;
            released = release;
            up = next > seen;
            from = seen;
            to = next;
            site = 0;
            met = false;
        }

        /** The thread's last step was none that counts anything. */
        void forget() {
            counter = null;
            released = null;
            site = 0;
            met = false;
        }

        /** The step just made is {@code madeAt}, and returned what the counter held before or after it. */
        void made(int madeAt, boolean before) {
            site = madeAt;
            returned = before ? from : to;
        }

        /** The step {@code comparedAt} was compared, with {@code one} and {@code other} on the two sides. */
        void meets(long one, long other, int comparedAt) {
            met = one == other && site == comparedAt && one == returned;
        }

        /** {@return {@link #completed} when the comparison {@link #meets} was last told of was met, else {@code null}} */
        HappensBefore.@Nullable Stamp found(int comparedAt) {
            if (!met) {
                return null;
            }
            met = false;
            return completed(returned, comparedAt);
        }

        /**
         * {@return what whoever finds {@code value} in the counter comes after, or {@code null} when it is
         * not what the step returned, when the counter was lowered and says nothing, or when the step was
         * the first and nobody came before it}
         *
         * @param comparedAt the step whose value was compared, as {@link #made} was given it
         */
        HappensBefore.@Nullable Stamp completed(long value, int comparedAt) {
            CounterKind counted = counter;
            if (counted == null || !up || site != comparedAt || value != returned) {
                return null;
            }
            HappensBefore.Stamp all = from == 0L ? null : released;
            forget();
            return counted.onlyWentUp() ? all : null;
        }

        /**
         * {@return what whoever took a permit by the step {@code testedAt} comes after, or {@code null} when that was not the
         * thread's last step, when it took none, or when nobody ever gave one back}
         *
         * @param testedAt the step whose sign was tested, as {@link #made} was given it
         */
        HappensBefore.@Nullable Stamp permitted(int testedAt) {
            CounterKind counted = counter;
            if (counted == null || up || site != testedAt || to < 0L || !counted.isGauge()) {
                return null;
            }
            forget();
            return counted.published();
        }
    }
}
