package se.deversity.asynctest.diagnostics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * A drain that gave up its turn with work still counted (#1950), fed exactly as the woven
 * {@code AtomicInteger} and {@code Executor.execute} hooks feed it.
 *
 * <p>The shape is the work-in-progress drain: a producer adds to a counter and schedules the drain
 * only when its add found the counter at 0, and the drain takes what it handled off the counter.
 * Every other add trusts the drain to come back for its work. The HiveMQ client's outgoing
 * handler stopped at a full send window, returned with work counted, and its acknowledgement path
 * rescheduled it only while resends remained, so every later publish waited forever.
 */
class MissedSignalDrainTest {

    /** An executor that queues nothing: what the tests judge is the counter, not the task. */
    static final class Loop implements Executor {
        @Override
        public void execute(Runnable command) {
            // the tests run the drain themselves, on a thread of their own
        }
    }

    /** The drain the tests schedule; its name is what a finding names. */
    static final class Drain implements Runnable {
        private final AtomicInteger counter;
        private final int take;
        private final CountDownLatch hold;
        /** Counted down once the take was handed to the hook, not only made. */
        final CountDownLatch took = new CountDownLatch(1);

        Drain(AtomicInteger counter, int take, CountDownLatch hold) {
            this.counter = counter;
            this.take = take;
            this.hold = hold;
        }

        @Override
        public void run() {
            add(counter, -take, null);
            took.countDown();
            try {
                hold.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static final Executor LOOP = new Loop();

    private static MissedSignalDetector run() {
        return new MissedSignalDetector(Duration.ZERO);
    }

    /** An add as a woven {@code getAndAdd} hands it over; the run watches a gated counter it adds to. */
    static void add(AtomicInteger counter, int delta, MissedSignalDetector run) {
        int previous = counter.getAndAdd(delta);
        if (MissedSignalDetector.agentCounterAdded(counter, previous, delta) && run != null) {
            run.agentWatch(counter);
        }
    }

    /** A schedule as the woven {@code Executor.execute} hands it over. */
    static void schedule(Runnable task, MissedSignalDetector run) {
        AtomicInteger gated = MissedSignalDetector.agentTaskScheduled(LOOP, task);
        if (gated != null && run != null) {
            run.agentWatch(gated);
        }
    }

    /** Runs {@code body} on a thread of its own and waits for it to end. */
    static void onAnotherThread(Runnable body) throws InterruptedException {
        Thread thread = new Thread(body, "drainer");
        thread.start();
        thread.join(10_000);
        assertFalse(thread.isAlive(), "the drainer did not finish");
    }

    /** The producer half: the first add finds 0 and schedules the drain, the others only count. */
    static Drain produce(AtomicInteger counter, int adds, int take, MissedSignalDetector run) {
        Drain drain = new Drain(counter, take, new CountDownLatch(0));
        add(counter, 1, run);
        schedule(drain, run);
        for (int i = 1; i < adds; i++) {
            add(counter, 1, run);
        }
        return drain;
    }

    static List<String> findings(MissedSignalDetector run) {
        return run.analyze().abandonedDrains;
    }

    @Test
    void aDrainThatReturnsWithWorkCountedIsReported() throws InterruptedException {
        MissedSignalDetector run = run();
        AtomicInteger counter = new AtomicInteger();
        Drain drain = produce(counter, 3, 2, run);
        onAnotherThread(drain);          // takes 2 of 3 and returns: 1 still counted
        add(counter, 1, run);            // finds 1, so it schedules nothing

        List<String> found = findings(run);
        assertEquals(1, found.size(), found::toString);
        String finding = found.get(0);
        assertTrue(finding.contains("Drain") && finding.contains("Loop"), finding);
        assertTrue(finding.contains("holds 2") && finding.contains("left 1") && finding.contains("1 add"), finding);
        assertTrue(run.analyze().hasIssues());
        assertTrue(run.analyze().toString().contains("work-in-progress"), run.analyze().toString());
    }

    @Test
    void aDrainThatTakesTheCounterToZeroIsSilent() throws InterruptedException {
        MissedSignalDetector run = run();
        AtomicInteger counter = new AtomicInteger();
        onAnotherThread(produce(counter, 3, 3, run));

        assertEquals(List.of(), findings(run));
        assertFalse(run.analyze().hasIssues());
    }

    @Test
    void aRescheduledDrainThatTakesNothingIsReported() throws InterruptedException {
        MissedSignalDetector run = run();
        AtomicInteger counter = new AtomicInteger();
        Drain drain = produce(counter, 5, 2, run);
        onAnotherThread(() -> {
            drain.run();                 // the window takes 2 of 5
            schedule(drain, null);       // and schedules itself again, which finds the window full
        });

        List<String> found = findings(run);
        assertEquals(1, found.size(), found::toString);
        assertTrue(found.get(0).contains("holds 3") && found.get(0).contains("left 3"), found.get(0));
    }

    @Test
    void aDrainStillRunningItsTaskIsSilent() throws InterruptedException {
        MissedSignalDetector run = run();
        AtomicInteger counter = new AtomicInteger();
        produce(counter, 3, 1, run);
        CountDownLatch hold = new CountDownLatch(1);
        Drain busy = new Drain(counter, 1, hold);
        Thread drainer = new Thread(busy, "busy-drainer");
        drainer.start();
        try {
            assertTrue(busy.took.await(10, TimeUnit.SECONDS));
            assertEquals(List.of(), findings(run), "the drain is still inside its task");
        } finally {
            hold.countDown();
            drainer.join(10_000);
        }
        assertEquals(1, findings(run).size(), "once it returned, the 2 left are abandoned");
    }

    @Test
    void aStallShorterThanTheThresholdIsSilent() throws InterruptedException {
        MissedSignalDetector run = new MissedSignalDetector(Duration.ofHours(1));
        AtomicInteger counter = new AtomicInteger();
        onAnotherThread(produce(counter, 3, 2, run));

        assertEquals(List.of(), findings(run));
    }

    @Test
    void aCounterNoDrainEverTookFromIsSilent() {
        MissedSignalDetector run = run();
        AtomicInteger counter = new AtomicInteger();
        produce(counter, 3, 2, run);     // scheduled, never run: a stuck executor, not this bug

        assertEquals(List.of(), findings(run));
    }

    @Test
    void anAddBetweenTheZeroAddAndTheScheduleOpensNoGate() throws InterruptedException {
        MissedSignalDetector run = run();
        AtomicInteger counter = new AtomicInteger();
        add(counter, 1, run);
        add(new AtomicInteger(5), 1, run);   // the schedule below is not the zero add's
        Drain drain = new Drain(counter, 1, new CountDownLatch(0));
        schedule(drain, run);
        add(counter, 1, run);
        onAnotherThread(drain);

        assertEquals(List.of(), findings(run));
    }

    @Test
    void aScheduleOnAnotherThreadOpensNoGate() throws InterruptedException {
        MissedSignalDetector run = run();
        AtomicInteger counter = new AtomicInteger();
        add(counter, 1, run);            // this thread's add finds 0
        Drain drain = new Drain(counter, 1, new CountDownLatch(0));
        onAnotherThread(() -> schedule(drain, run));
        counter.addAndGet(2);            // work the drain below leaves counted
        onAnotherThread(drain);

        assertEquals(List.of(), findings(run));
    }

    @Test
    void aGateIsJudgedOnlyByARunThatAddedToIt() throws InterruptedException {
        MissedSignalDetector adder = run();
        MissedSignalDetector bystander = run();
        AtomicInteger counter = new AtomicInteger();
        onAnotherThread(produce(counter, 3, 2, adder));

        assertEquals(1, findings(adder).size());
        assertEquals(List.of(), findings(bystander));
    }

    @Test
    void anEvictedGateIsNoLongerJudged() throws InterruptedException {
        MissedSignalDetector run = run();
        AtomicInteger first = new AtomicInteger();
        onAnotherThread(produce(first, 3, 2, run));
        AtomicInteger[] others = new AtomicInteger[MissedSignalDetector.MAX_DRAIN_GATES];
        for (int i = 0; i < others.length; i++) {
            others[i] = new AtomicInteger();
            produce(others[i], 1, 1, null);
        }

        assertEquals(List.of(), findings(run), "its drains are no longer seen, so its stall cannot be read");
        assertTrue(MissedSignalDetector.drainGates() <= MissedSignalDetector.MAX_DRAIN_GATES);
    }
}
