package se.deversity.asynctest;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.telemetry.ControlledSchedule;

/**
 * One invocation round of one run. Compared by identity, so round 1 of one run is never round
 * 1 of another; {@link OperationHistory} keys a round's operations and subject on it (#924).
 */
final class Round {

    private final int number;
    private final int workers;
    /** Whether a history recorded in the round, and so may have to say after the run how it went (#2337). */
    private volatile boolean recorded;
    /** What the round's controlled schedule did, once the round is over; {@code null} without one (#2337). */
    private volatile ControlledSchedule.@Nullable Summary schedule;
    /** Who ran when in the round, kept as text: the schedule itself holds on to the threads and locks of the test. */
    private volatile @Nullable String interleaving;

    Round(int number, int workers) {
        this.number = number;
        this.workers = workers;
    }

    /** {@return the round's position in its run, from 1} */
    int number() {
        return number;
    }

    /** {@return how many workers the round runs, which a re-run of its scenario needs (#1025)} */
    int workers() {
        return workers;
    }

    /** A history records in the round, so what is said of it has to outlive its schedule. */
    void recorded() {
        recorded = true;
    }

    /** The round's controlled schedule is over. */
    void closed(ControlledSchedule over, ControlledSchedule.Summary summary) {
        if (recorded) {
            interleaving = over.interleaving();
        }
        schedule = summary;
    }

    /** {@return what the round's controlled schedule did, or {@code null} for a round the machine interleaved} */
    ControlledSchedule.@Nullable Summary schedule() {
        return schedule;
    }

    /** {@return who ran when in a controlled round that a history recorded in, or {@code null} when there is nothing to say} */
    @Nullable String interleaving() {
        return interleaving;
    }
}
