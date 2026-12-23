package se.deversity.asynctest.runner;

import org.jspecify.annotations.Nullable;

import java.lang.ref.WeakReference;
import java.util.Collection;
import java.util.Queue;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The virtual workers that runs of this JVM gave up on and that are still alive (#1786).
 *
 * <p>A body in a spin loop never leaves its carrier thread and ignores the interrupt, so once as
 * many spin as there are carriers, no virtual thread runs for the rest of the JVM and every later
 * run times out with nothing wrong in it. The runner asks here before it picks its workers, and
 * again when it times out.
 *
 * <p>Process-wide, since the carriers are. A thread is held weakly and forgotten once it ends.
 */
final class AbandonedWorkers {

    /** How long a new virtual thread may take to start before the carriers count as held. */
    private static final long PROBE_MS = 500;

    private static final Queue<Left> LEFT = new ConcurrentLinkedQueue<>();

    /** The last probe; one that never ran is waited for again, so probes do not pile up. */
    private static final AtomicReference<@Nullable CountDownLatch> PROBE = new AtomicReference<>();

    private record Left(WeakReference<Thread> thread, String test) {

        boolean ended() {
            Thread t = thread.get();
            return t == null || !t.isAlive();
        }

        boolean running() {
            Thread t = thread.get();
            return t != null && t.getState() == Thread.State.RUNNABLE;
        }
    }

    private AbandonedWorkers() {
    }

    /**
     * Keeps the workers that are still alive after their run shut down.
     *
     * @param workers the workers still inside the run's body
     * @param test    the name of the test they belong to
     */
    static void remember(Collection<Thread> workers, String test) {
        for (Thread worker : workers) {
            if (worker.isVirtual() && worker.isAlive()) {
                LEFT.add(new Left(new WeakReference<>(worker), test));
            }
        }
    }

    /**
     * {@return the tests whose leftover workers keep a new virtual thread from starting, or an
     * empty set when one starts} Costs nothing unless a run left workers behind.
     */
    static Set<String> testsHoldingTheCarriers() throws InterruptedException {
        LEFT.removeIf(Left::ended);
        return LEFT.isEmpty() || aVirtualThreadStarts(PROBE_MS) ? Set.of() : tests();
    }

    /** {@return how many workers are kept right now} */
    static int remembered() {
        return LEFT.size();
    }

    /** {@return whether a new virtual thread starts within {@code withinMs}} */
    static boolean aVirtualThreadStarts(long withinMs) throws InterruptedException {
        CountDownLatch probe = PROBE.get();
        if (probe == null || probe.getCount() == 0) {
            probe = new CountDownLatch(1);
            PROBE.set(probe);
            Thread.ofVirtual().start(probe::countDown);
        }
        return probe.await(withinMs, TimeUnit.MILLISECONDS);
    }

    private static boolean carriersHeldByOthers() {
        try {
            return !aVirtualThreadStarts(PROBE_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static Set<String> tests() {
        Set<String> names = new TreeSet<>();
        LEFT.forEach(left -> names.add(left.test));
        return names;
    }

    /**
     * {@return what a timed-out run on virtual threads says about the carriers, or ""} Names earlier
     * runs' workers that still run. Without any, it tries whether a virtual thread starts at all: the
     * runner cannot see the ones a body started itself (#1790). Asked only after a timeout, so a run
     * that passes pays nothing.
     */
    static String timeoutNote() {
        Set<String> names = new TreeSet<>();
        int running = 0;
        for (Left left : LEFT) {
            if (left.running()) {
                running++;
                names.add(left.test);
            }
        }
        if (running == 0) {
            return carriersHeldByOthers() ? " No new virtual thread can start: running virtual threads hold"
                    + " every carrier thread. Look for one that spins, here or in a test that ran before and"
                    + " started it itself." : "";
        }
        return " " + running + " virtual thread(s) left by an earlier test ("
                + String.join(", ", names) + ") are still running and may hold the carrier threads this run"
                + " needed: look at that test first.";
    }
}
