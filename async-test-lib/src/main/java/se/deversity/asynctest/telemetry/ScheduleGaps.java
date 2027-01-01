package se.deversity.asynctest.telemetry;

import org.jspecify.annotations.Nullable;

/**
 * What the lines that name a seed have in common: the annotation that repeats the round or the run, and what a controlled
 * schedule did not decide. One wording for a round that failed in its run and for one a check found wrong after it (#2337).
 *
 * @since 1.17.0
 */
public final class ScheduleGaps {

    private ScheduleGaps() { }

    /**
     * {@return the {@code @AsyncTest} to run again with, its values filled in, so nothing is left to look up (#2338)}
     *
     * @param threads    how many workers ran, which a seed needs too and {@code threadCounts} changes between runs of one test
     * @param seed       the attribute the seed belongs to, {@code replaySeed} or {@code runSeed}
     * @param value      the seed
     * @param controlled whether the round ran under a controlled schedule
     * @param depth      the schedule's depth, which is named when it is not the default: a seed replays at its own depth only (#2111)
     */
    public static String annotation(int threads, String seed, long value, boolean controlled, int depth) {
        return "@AsyncTest(threads = " + threads + ", " + seed + " = " + value + "L"
                + (controlled && depth != ControlledSchedule.DEPTH ? ", scheduleDepth = " + depth : "")
                + (controlled ? ", controlledSchedule = true)" : ")");
    }

    /**
     * {@return what was not decided, as part of a sentence, or "" when the schedule decided everything and its seed replays}
     *
     * @param escapes times a worker stopped without reaching a scheduling point
     * @param outside times work of the run was seen on a thread the schedule does not control
     */
    public static String said(long escapes, long outside) {
        return said(escapes, outside, 0);
    }

    /**
     * {@return the same, with the agent option that helps named where it does (#2113)}
     *
     * @param escapes    times a worker stopped without reaching a scheduling point
     * @param outside    times work of the run was seen on a thread the schedule does not control
     * @param atMonitors how many of the escapes came where the JVM chose who enters a {@code synchronized} method
     * @since 1.18.0
     */
    public static String said(long escapes, long outside, long atMonitors) {
        String left = escapes == 0 ? "" : escapes + " time(s) a worker stopped without reaching a scheduling point"
                + " (blocked, slept or waited) and left the schedule"
                + (atMonitors == 0 ? "" : " (" + atMonitors + " of them where the JVM chose who enters a synchronized method,"
                        + " which the agent option synchronizedMethods=true leaves to the seed)");
        String beside = outside == 0 ? "" : outside + " time(s) work started on a thread the schedule does not control"
                + " (a scheduled, batch or fork/join task, or a stage of a future)";
        return left.isEmpty() || beside.isEmpty() ? left + beside : left + ", and " + beside;
    }

    /**
     * {@return the sentence that follows a promise to replay when a thread nobody knows was in woven code, or ""}
     *
     * @param stranger the thread's name, {@code null} for none (#2321)
     * @since 1.18.0
     */
    public static String unless(@Nullable String stranger) {
        return stranger == null ? "" : " The thread \"" + stranger + "\" was in woven code meanwhile, and nothing connects it"
                + " to this run: if the body gave it work, a replay may interleave differently.";
    }
}
