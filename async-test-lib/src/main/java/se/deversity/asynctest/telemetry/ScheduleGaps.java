package se.deversity.asynctest.telemetry;

/**
 * Says what a controlled schedule did not decide: one wording for a round that failed in its run and for one a check found
 * wrong after it (#2337).
 *
 * @since 1.18.0
 */
public final class ScheduleGaps {

    private ScheduleGaps() { }

    /**
     * {@return what was not decided, as part of a sentence, or "" when the schedule decided everything and its seed replays}
     *
     * @param escapes times a worker stopped without reaching a scheduling point
     * @param outside times work of the run was seen on a thread the schedule does not control
     */
    public static String said(long escapes, long outside) {
        String left = escapes == 0 ? "" : escapes + " time(s) a worker stopped without reaching a scheduling point"
                + " (blocked, slept or waited) and left the schedule";
        String beside = outside == 0 ? "" : outside + " time(s) work started on a thread the schedule does not control"
                + " (a scheduled, batch or fork/join task, or a stage of a future)";
        return left.isEmpty() || beside.isEmpty() ? left + beside : left + ", and " + beside;
    }
}
