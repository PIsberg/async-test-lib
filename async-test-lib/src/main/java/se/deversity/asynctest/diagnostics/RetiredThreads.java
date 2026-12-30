package se.deversity.asynctest.diagnostics;

import java.util.Arrays;

/**
 * The threads of finished rounds, whose entries a new {@link HappensBefore.Stamp} leaves out ({@link HappensBefore#retire}).
 * Those of finished runs are {@link RunStart}'s.
 */
final class RetiredThreads {

    /**
     * Workers of rounds that have finished, and threads the bodies started that had ended before a
     * later round opened (#1861), by id, whose entries no stamp built since needs (#1857). A lookup
     * allocates nothing: a set of boxed ids cost a {@code Long} per lookup, which pushed recording
     * past its allocation budget on JDK 21 and 25. A retirement allocates only when the set
     * doubles: a sorted copy of every id per round cost 8 bytes per id the run had retired, 16
     * when the new ids arrive out of order, as the runner's do, which passed invariant 15's budget
     * near round 2,500 of a virtual-thread run with a helper per body (#2136).
     * A detector pairs only accesses of the same round, and stamps never change once built, so a
     * finished round's own comparisons keep every entry. Virtual workers are a new thread per body,
     * and without this a clock passed through one shared field gained an entry per body ever run.
     */
    private static volatile RetiredIds retired = RetiredIds.holding(0);

    /**
     * How many ids {@link #retired} holds, published after each change, so the check that
     * {@code covers} and {@code join} of a stamp make on every call is one load. A stale value is harmless: 0
     * skips a lookup, which keeps an entry, and a count above the set's only costs a probe.
     */
    private static volatile int retiredCount;

    /** Guards changes to {@link #retired}; readers take the set as it is, without it. */
    private static final Object RETIRING = new Object();

    private RetiredThreads() {
    }

    static void add(long... threads) {
        synchronized (RETIRING) {
            RetiredIds ids = retired;
            if (!ids.fits(threads.length)) {
                ids = ids.rebuilt(RetiredIds.NOTHING, threads.length);
            }
            for (long thread : threads) {
                ids.add(thread);
            }
            retired = ids;
            retiredCount = ids.size();
        }
    }

    static void remove(long... threads) {
        synchronized (RETIRING) {
            long[] gone = threads.clone();
            Arrays.sort(gone);
            RetiredIds kept = retired.rebuilt(gone, 0);
            retired = kept;
            retiredCount = kept.size();
        }
    }

    /** {@return whether a new stamp may leave any thread out} */
    static boolean any() {
        return retiredCount > 0 || RunStart.any();
    }

    /** {@return whether {@code thread}'s entry may be left out of a new stamp, never {@code keep}'s} */
    static boolean has(long thread, long keep) {
        return thread != keep && ((retiredCount > 0 && retired.contains(thread)) || RunStart.forgets(thread));
    }
}
