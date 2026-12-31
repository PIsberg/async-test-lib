package se.deversity.asynctest.telemetry;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.SiteCapture;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Who ran when in one controlled round: each stretch in which one thread ran and nobody else did, with why and where it
 * stopped. A failed round prints it beside its seed (#2337), since the seed brings the interleaving back and does not say
 * what it is.
 *
 * <p>The schedule writes it with its lock held as the round changes hands, and nothing that decides who runs next reads it.
 * Of a long round the first and the last {@link #KEPT} turns are kept.
 */
final class Turns {

    /** How many turns are kept from the start of the round, and how many from its end. */
    private static final int KEPT = 20;

    /** Why a thread's turn ended. */
    enum Stop {
        /** At a scheduling point where it could have gone on: the schedule put another thread in between. */
        CUT("paused"),
        LOCK("waited for a lock"),
        CHILD("waited for a thread or task it had started"),
        OUTSIDE("waited at a rendezvous"),
        /** It stopped, or ran for long, without reaching a point, so the round went on beside it. */
        ESCAPED("left the schedule"),
        ENDED("ran to its end"),
        RUNNING("was still running when the round closed");

        private final String said;

        Stop(String said) {
            this.said = said;
        }

        /**
         * {@return why a thread in {@code status} does not run}
         *
         * @param lock  whether it waits for a lock or monitor another thread has
         * @param child whether it waits for a thread or task of its own
         */
        static Stop of(ControlledSchedule.Status status, boolean lock, boolean child) {
            return switch (status) {
                case DONE -> ENDED;
                case ESCAPED -> ESCAPED;
                case OUTSIDE -> OUTSIDE;
                case RUNNING -> RUNNING;
                default -> lock ? LOCK : child ? CHILD : CUT;
            };
        }
    }

    /** One stretch; {@code site} is where the thread stopped, or {@code null} where it was not the one to say so. */
    private record Turn(int number, String thread, long points, Stop stop, SiteCapture.@Nullable Site site) {

        String line() {
            return "  " + number + ". " + thread + ": " + points + (points == 1 ? " point, " : " points, ") + stop.said
                    + (site == null ? "" : " at " + site.render());
        }
    }

    private final List<Turn> first = new ArrayList<>();
    private final Deque<Turn> latest = new ArrayDeque<>();
    /** The turn of the thread that stopped last, until another thread runs or it goes on itself. */
    private @Nullable Turn stopped;
    private int switches;
    private int cuts;
    /** The round's step count when the current turn began. */
    private long begun;

    /** {@return how often the round went from one thread to another} */
    int switches() {
        return switches;
    }

    /** The thread that ran last runs again, with nobody in between: its turn is not over. */
    void goesOn() {
        stopped = null;
    }

    /**
     * The thread that ran last has stopped. Told again before another one runs, the first reason stands: a thread that waited
     * at a rendezvous is merely ready by the time somebody else is picked.
     *
     * @param thread the thread, or {@code null} for a task that no thread has begun
     * @param steps  the round's step count
     */
    void stops(@Nullable Thread thread, Stop stop, long steps) {
        if (stopped == null) {
            stopped = turn(thread, stop, steps);
        }
    }

    /** Another thread runs from here on. */
    void next(long steps) {
        Turn over = stopped;
        if (over == null) {
            return;
        }
        stopped = null;
        begun = steps;
        switches++;
        if (over.stop == Stop.CUT) {
            cuts++;
        }
        if (first.size() < KEPT) {
            first.add(over);
            return;
        }
        latest.addLast(over);
        if (latest.size() > KEPT) {
            latest.removeFirst();
        }
    }

    private Turn turn(@Nullable Thread thread, Stop stop, long steps) {
        boolean here = Thread.currentThread().equals(thread); // Thread keeps Object.equals: identity
        return new Turn(switches + 1, thread == null ? "a task no thread had begun" : thread.getName(), steps - begun, stop,
                here && stop != Stop.ENDED && stop != Stop.RUNNING ? SiteCapture.capture().orElse(null) : null);
    }

    /**
     * {@return the round's turns, one a line under a heading, or {@code null} when one thread ran and nothing more is to say}
     *
     * @param thread the thread that ran last
     * @param stop   what became of it
     * @param steps  the round's step count
     */
    @Nullable String describe(@Nullable Thread thread, Stop stop, long steps) {
        if (switches == 0) {
            return null;
        }
        List<Turn> end = new ArrayList<>(latest);
        end.add(stopped == null ? turn(thread, stop, steps) : stopped);
        if (end.size() > KEPT) {
            end.remove(0);
        }
        StringBuilder said = new StringBuilder("[AsyncTest] How the round ran, one thread at a time (").append(switches)
                .append(switches == 1 ? " switch, " : " switches, ").append(cuts == 0 ? "none" : cuts)
                .append(" in the middle of a thread's work):");
        first.forEach(turn -> said.append('\n').append(turn.line()));
        int between = switches + 1 - first.size() - end.size();
        if (between > 0) {
            said.append("\n  ... ").append(between).append(" more");
        }
        end.forEach(turn -> said.append('\n').append(turn.line()));
        return said.toString();
    }
}
