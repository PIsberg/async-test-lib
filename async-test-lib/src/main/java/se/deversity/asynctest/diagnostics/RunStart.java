package se.deversity.asynctest.diagnostics;

import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.List;

/**
 * A run under way, and the threads its clocks may forget: those that had ended before it began (#2342).
 *
 * <p>The detectors pair only accesses of one round, so no stamp built during the run needs such a thread's entry.
 * {@link RetiredThreads} covers the threads that end while the run lasts and forgets them with it, so the workers of
 * every run before stayed in each clock the next one touched: with a lock that all tests of a suite share, one entry
 * per worker per run up to {@link HappensBefore#MAX_ENTRIES}, 12 bytes each in every stamp built.
 *
 * <p>Thread ids only go up, so {@link #floor} separates the threads made before the run from those made since. Being
 * older is not enough: a pool thread may do its last work in this run. So the older threads still running when it
 * began are kept, and so is one that gets its clock later. While runs overlap, the one that began first decides.
 */
final class RunStart {

    /** The runs under way, in the order they began; replaced whole under {@link #CHANGING}. */
    private static volatile List<RunStart> underWay = List.of();

    private static final Object CHANGING = new Object();

    /** The id of a thread made when the run began and never started. */
    final long floor =
            Thread.ofPlatform().inheritInheritableThreadLocals(false).unstarted(() -> { }).threadId();

    /**
     * The older threads that may still record. Changed under {@link #CHANGING} and read without it: a thread is in
     * here before any stamp with its entry leaves it.
     */
    private volatile RetiredIds kept = RetiredIds.holding(0);

    /** Whether {@link #kept} has the threads that were running; until then the run forgets nobody. */
    private volatile boolean complete;

    private RunStart() {
    }

    static RunStart begin() {
        synchronized (CHANGING) {
            RunStart run = new RunStart();
            List<RunStart> more = new ArrayList<>(underWay);
            more.add(run);
            underWay = List.copyOf(more);
            // Pairs with the fence in clockMade: a thread that gets its clock just now is either found by the walk
            // below, or finds this run and adds itself.
            VarHandle.fullFence();
            RunningThreads.forEach(run::keep);
            run.complete = true;
            return run;
        }
    }

    static void end(RunStart ended) {
        synchronized (CHANGING) {
            underWay = underWay.stream().filter(run -> run != ended).toList(); // NOPMD CompareObjectsWithEquals - this very run
        }
    }

    /** {@code thread} got its clock and is listed in {@link RunningThreads}. */
    static void clockMade(long thread) {
        VarHandle.fullFence();
        List<RunStart> runs = underWay;
        if (runs.isEmpty() || thread >= runs.get(runs.size() - 1).floor) {
            return; // made since the last run began, as nearly every one is
        }
        synchronized (CHANGING) {
            for (RunStart run : underWay) {
                if (thread < run.floor) {
                    run.keep(thread);
                }
            }
        }
    }

    static boolean any() {
        return !underWay.isEmpty();
    }

    /** {@return whether {@code thread} had ended before every run under way began} Allocates nothing. */
    static boolean forgets(long thread) {
        List<RunStart> runs = underWay;
        if (runs.isEmpty()) {
            return false;
        }
        RunStart first = runs.get(0);
        return first.complete && thread < first.floor && !first.kept.contains(thread);
    }

    private void keep(long thread) {
        RetiredIds ids = kept;
        if (!ids.fits(1)) {
            ids = ids.rebuilt(RetiredIds.NOTHING, ids.size() + 1);
        }
        ids.add(thread);
        kept = ids;
    }
}
