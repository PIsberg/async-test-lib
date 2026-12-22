package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import java.lang.ref.WeakReference;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

/**
 * Detects missed (lost) signals: a {@code notify()} or {@code notifyAll()} that found no thread
 * waiting, followed by a wait that received no notify of its own.
 *
 * <p>The missed-signal bug is a wait with no state predicate, entered after the signal it needs:
 *
 * <pre>{@code
 * // Thread A (runs first)
 * synchronized (monitor) {
 *     monitor.notify();   // nobody is waiting: the signal is discarded
 * }
 *
 * // Thread B (runs second)
 * synchronized (monitor) {
 *     monitor.wait();     // nothing records that A already signalled: blocks forever
 * }
 * }</pre>
 *
 * <p>A notify with nobody waiting is <em>not</em> reported on its own. It is also how correct
 * code behaves: when A sets {@code dataReady = true} before notifying and B waits in
 * {@code while (!dataReady) monitor.wait()}, B finds the flag already set and never waits, so
 * nothing is lost. What distinguishes the bug is what happens next: a wait that begins after the
 * lost notify and then receives no notify at all, because it ended unsignalled (a timed
 * {@code wait} ran out) or was still waiting when the run was analysed.
 *
 * <p>Each wait is matched to the wakeup recorded by the same thread, so a wakeup from a thread
 * that never recorded a wait changes nothing (#586: it used to decrement a shared counter and
 * erase a live waiter, making the next notify read as lost).
 *
 * <p><strong>Say whether the wait is guarded.</strong> The detector cannot see the predicate, so
 * {@link #recordWait(Object, boolean)} asks the caller (#599). A guarded wait is never reported:
 * its loop re-tests the state a lost notify would have changed, so a consumer polling after the
 * last producer finished, whose timed wait runs out by design, stays silent. An unguarded wait is
 * judged against every notify lost before it, so a lost notify followed by one that reached some
 * other waiter no longer hides it. The forms that do not say ({@link #recordWait(Object)},
 * {@link #recordWait(String)}) keep the #586 rule: a wait is judged on the notify just before it,
 * which reports the guarded poll above and misses the hidden unguarded wait. Record the monitor
 * itself rather than a name where you can: named conditions share state with every other monitor
 * recorded under the same name.
 *
 * <p><strong>Or record the loop.</strong> A caller that records every predicate evaluation with
 * {@link #recordPredicateCheck(Object, boolean)} (#635) lets the detector confirm an undeclared
 * wait as a loop's from the waiting thread's own next events on the condition, in the same
 * invocation round (#656): a check right after the wakeup that finds the predicate satisfied, or
 * one that finds it unsatisfied followed by another wait. A wait reached through that back-edge is
 * also confirmed when its last check is unsatisfied and no wait follows, which is how a bounded
 * poll gives up. Anything else closes the window: a notify by the waiter, a wait with no check
 * before it, or the end of the round. {@code if (!ready) wait()} followed later by a check that
 * finds {@code ready} still false is therefore reported. A wait that can no longer be confirmed is
 * folded into a count, so the detector keeps at most one woken wait per thread per condition.
 *
 * <p>What the recorded sequence alone cannot distinguish, because the calls are identical:
 * {@code if (!ready) wait()} followed later in the same body by a check that finds {@code ready}
 * true reads as a loop that exited; and two consecutive {@code if (!ready) wait()} blocks read as a
 * loop that waited again.
 *
 * <p><strong>Or mark the loops.</strong> {@link #recordLoopStart(Object)} before a
 * {@code while (!ready)} loop and {@link #recordLoopEnd(Object)} after it (in a {@code finally})
 * give the detector the back-edge the calls do not carry (#669). Marks are per monitor: once any
 * thread has marked a loop on a monitor, a wait on it recorded without a {@code guarded} flag is a
 * loop's when its thread is inside a marked loop on that monitor, and an {@code if}'s otherwise,
 * judged like {@code recordWait(monitor, false)} whatever predicate checks surround it. Both shapes
 * above are then reported. A monitor nobody marks keeps the reading of the paragraph above, and a
 * wait recorded before the monitor's first mark is read that way too, so mark a loop before the
 * waits it should decide. An explicit {@code guarded} flag still wins over a mark.
 *
 * <p><strong>Or attach the agent.</strong> With {@code collections=true} the agent weaves
 * {@code Object.wait}, {@code notify} and {@code notifyAll} in the included classes, so the waiter
 * set a notify is judged against is the threads really inside {@code wait()}, read under the
 * monitor both calls hold, and nothing has to be recorded (#694). The weaver also marks every
 * backward jump that encloses a woven wait, which is the loop's back-edge: an observed wait whose
 * thread reaches that jump after waking, in the same round, is a loop's and is never reported. An
 * observed wait with no back-edge behind it is an {@code if}'s and is judged like
 * {@code recordWait(monitor, false)}. A wait the body recorded itself is not observed a second
 * time, so a record always wins over the weave. What the weave cannot see: a loop in one method
 * around a bare {@code wait()} in another reads as an {@code if}, and {@code do { wait(); }
 * while (!ready)}, which waits before it tests, reads as a loop.
 *
 * <p><strong>A drain with work still counted (#1950).</strong> The agent also feeds a lost wakeup
 * with no monitor in it. In a work-in-progress drain only the add that finds a counter at 0
 * schedules the drain, and every other add trusts the running drain to come back for its work. An
 * {@code AtomicInteger} add from 0, or one through an {@code AtomicIntegerFieldUpdater} on a
 * {@code volatile int} field ({@link #agentUpdaterAdded}, #2105), or the same on an {@code AtomicLong}
 * or a {@code volatile long} field ({@link #agentLongCounterAdded}, {@link #agentLongUpdaterAdded}), followed on the same thread by
 * {@code Executor.execute}, a {@code submit(Runnable)} or an immediate {@code schedule} (#2105) makes the counter that task's
 * gate ({@link #agentCounterAdded}, {@link #agentTaskScheduled}); a negative add on it is the drain taking work off, from whatever thread. On a gate, a swap, update or store that
 * landed counts as the add it made ({@link #agentCounterSwapped}, #2105), but a swap opens no gate. A run whose threads added to the
 * counter reports it at analysis when the counter is above 0, nothing has taken from it and no add
 * has found it at 0 for {@link #DRAIN_STALLED_AFTER}, and no other thread is inside the task. A
 * counter nothing took from, one first taken from outside the task (a gauge), and one that
 * schedules the same task from above 0 (tasks in flight) are no gates. A task the executor has not
 * run since the add from 0 reads the same as a drain that ran and took nothing, and is reported
 * too. A delayed schedule of the gate's own task, the drain re-arming itself, defers that judgement
 * until the delay, at most {@link #MAX_DEFERRAL_NANOS}, has ended ({@link #agentScheduleDeferred}),
 * and so does a delayed schedule of a task of the drain's class made from inside one of its passes,
 * taken or not, but only up to {@link #DRAIN_PASS_DEFERRAL_LIMIT} past the last take or add from 0
 * (#2148): such a task may be a timeout rather than a re-arm. A gate whose passes re-armed it twice or
 * more since that progress, each once the earliest one before it was half way due, the latest due past that limit and still
 * recent, is reported apart, as a drain that kept re-arming itself without taking, at {@code MEDIUM}: a
 * back-off and a heartbeat beside an abandoned drain read alike.
 * The gates are static, since the drain usually runs on an executor no run started, and held
 * weakly, at most {@link #MAX_DRAIN_GATES} at once.
 *
 * <p>Usage:
 * <pre>{@code
 * @AsyncTest(threads = 4, includes = DetectorType.MISSED_SIGNAL)
 * void testMissedSignal() throws InterruptedException {
 *     MissedSignalDetector detector = AsyncTestContext.missedSignalDetector();
 *
 *     synchronized (monitor) {
 *         detector.recordNotify(monitor);
 *         monitor.notify();
 *     }
 *     synchronized (monitor) {
 *         detector.recordWait(monitor, false); // no predicate loop around this wait
 *         monitor.wait(100);
 *         detector.recordWakeup(monitor);
 *     }
 * }
 * }</pre>
 */
public class MissedSignalDetector implements RoundScoped {

    /** What the caller said about the loop around a wait. */
    private enum Guard {
        /** Recorded without saying: decided on the notify just before the wait (#586). */
        UNKNOWN,
        /** Inside a loop that re-tests the state predicate: never a missed signal (#599). */
        GUARDED,
        /** No predicate: judged against every notify lost before the wait (#599). */
        UNGUARDED,
        /**
         * Seen by the agent, not recorded (#694): judged as unguarded unless its thread reaches
         * the enclosing loop's back-edge after waking.
         */
        OBSERVED
    }

    /** A recorded wait whose wakeup has not been recorded yet. */
    private static final class OpenWait {
        final Thread thread;
        final Guard guard;
        /** The condition's notify count when the wait began. */
        final long notifiesAtStart;
        /** Whether the most recent notify before this wait found nobody waiting. */
        final boolean afterLostNotify;
        /** How many notifies before this wait found nobody waiting. */
        final int lostNotifiesAtStart;
        /** Whether this wait is the loop's back-edge: its thread re-tested and waited again. */
        final boolean loopObserved;
        /**
         * Whether the thread is one the run handed work to and not one of its workers (#1339).
         * Such a thread may outlive the run, so its wait is never judged while it is still open.
         */
        final boolean helper;

        OpenWait(Thread thread, Guard guard, long notifiesAtStart, boolean afterLostNotify,
                 int lostNotifiesAtStart, boolean loopObserved, boolean helper) {
            this.helper = helper;
            this.thread = thread;
            this.guard = guard;
            this.notifiesAtStart = notifiesAtStart;
            this.afterLostNotify = afterLostNotify;
            this.lostNotifiesAtStart = lostNotifiesAtStart;
            this.loopObserved = loopObserved;
        }

        /** {@return whether this wait needed a notify that was lost and none has arrived since} */
        boolean missedItsSignal(long notifiesNow) {
            boolean noNotifySince = notifiesNow == notifiesAtStart;
            return switch (guard) {
                // The loop re-tests the state a lost notify would have changed, so the notify it
                // did not see cannot strand it; a guarded poll that times out is how it ends.
                case GUARDED -> false;
                // A later notify consumed by another waiter does not give back one already lost.
                case UNGUARDED, OBSERVED -> lostNotifiesAtStart > 0 && noNotifySince;
                case UNKNOWN -> afterLostNotify && noNotifySince;
            };
        }
    }

    /**
     * An undeclared wait its thread has woken from, which that thread's next events on the
     * condition in the same round may still confirm as a loop's (#635, #656).
     */
    private static final class PendingWait {
        /** Whether the wait, judged unguarded, needed a lost notify and none arrived before the wakeup. */
        final boolean missedItsSignal;
        /** Whether the wait itself followed a back-edge of its thread's loop. */
        final boolean loopObserved;
        /** The invocation round the wakeup was recorded in. */
        final long epoch;
        /** Whether the agent saw this wait; only such a wait is confirmed by a woven back-edge. */
        final boolean observed;
        /** Whether a check after the wakeup found the predicate unsatisfied. */
        boolean checkedUnsatisfied;
        /**
         * Whether the thread is one the run handed work to (#1339): no round's end stops it, so
         * its back-edge counts in whichever round it comes, and nothing settles the wait for it
         * until it has {@link ConditionState#leftBehind(Thread, PendingWait) left it behind}.
         */
        final boolean helper;

        PendingWait(boolean missedItsSignal, boolean loopObserved, long epoch, boolean observed,
                    boolean helper) {
            this.helper = helper;
            this.missedItsSignal = missedItsSignal;
            this.loopObserved = loopObserved;
            this.epoch = epoch;
            this.observed = observed;
        }

        /**
         * {@return whether the wait was a loop's when no further wait follows} A loop that has
         * already waited again and now finds its predicate still unsatisfied is a bounded poll
         * giving up; a first wait with no back-edge behind it has shown no loop at all.
         */
        boolean confirmedWithoutAnotherWait() {
            return checkedUnsatisfied && loopObserved;
        }
    }

    /** One condition's wait/notify history. Every field is guarded by the instance's monitor. */
    private static final class ConditionState {
        final String label;
        private final List<OpenWait> openWaits = new ArrayList<>();
        /**
         * At most one per thread: the latest undeclared wait it woke from, kept only until the
         * thread's next event on this condition or the end of its round settles it.
         */
        private final Map<Thread, PendingWait> pendingWaits = new HashMap<>();
        /** Settled waits that ended without the notify they needed. */
        private int unsignalledWaits;
        private long notifies;
        private int notifiesWithNoWaiter;
        /**
         * {@link #notifiesWithNoWaiter} when the current round began. A wait the agent observed
         * is judged only against notifies lost in its own round (#1501): one lost in an earlier
         * round was a different round's hand-off.
         */
        private int lostBeforeThisRound;
        private boolean lastNotifyLost;
        /**
         * Where the first wait that began after a lost notify was made, for the report (#1727). Read
         * once per condition, and only after a notify found nobody, so correct code rarely pays.
         */
        private SiteCapture.@Nullable Site waitedAt;
        /** Whether any thread has marked a loop on this condition; its marks then decide (#669). */
        private boolean loopsMarked;
        /** How many marked loops each thread is inside; a thread leaves the map at depth zero. */
        private final Map<Thread, Integer> openLoops = new HashMap<>();
        /**
         * Threads whose recorded notify the woven {@code notify()} behind it has not reached yet,
         * so that call is not counted a second time (#694). Emptied at every round start.
         */
        private final Set<Thread> recordedNotifies = new HashSet<>();

        ConditionState(String label) {
            this.label = label;
        }

        synchronized void loopStarted(Thread thread) {
            loopsMarked = true;
            openLoops.merge(thread, 1, Integer::sum);
        }

        synchronized void loopEnded(Thread thread) {
            // An end with no start finds no entry and closes nothing; at depth one the null
            // result removes the thread, so the map only ever holds threads inside a loop.
            openLoops.computeIfPresent(thread, (t, depth) -> depth <= 1 ? null : depth - 1);
        }

        /** {@return whether the wait was taken; an observed wait behind a recorded one is not} */
        synchronized boolean waitStarted(Thread thread, Guard declared, long epoch) {
            return waitStarted(thread, declared, epoch, false);
        }

        synchronized boolean waitStarted(Thread thread, Guard declared, long epoch, boolean helper) {
            Guard guard = declared;
            if (guard == Guard.OBSERVED) {
                for (OpenWait open : openWaits) {
                    if (open.thread.equals(thread)) {
                        return false; // the body recorded this wait, and what it declared stands
                    }
                }
                if (openLoops.containsKey(thread)) {
                    guard = Guard.GUARDED; // inside a loop the body marked (#669)
                }
            } else if (guard == Guard.UNKNOWN && loopsMarked) {
                // The marks carry the back-edge: inside one the wait is a loop's, outside an if's.
                guard = openLoops.containsKey(thread) ? Guard.GUARDED : Guard.UNGUARDED;
            }
            PendingWait previous = pendingWaits.remove(thread);
            boolean backEdge = false;
            if (previous != null) {
                // Re-tested after the wakeup, found the predicate false, and waited again: a loop.
                backEdge = previous.epoch == epoch && previous.checkedUnsatisfied;
                settle(previous, backEdge || previous.confirmedWithoutAnotherWait());
            }
            int lost = guard == Guard.OBSERVED ? notifiesWithNoWaiter - lostBeforeThisRound
                    : notifiesWithNoWaiter;
            if (lastNotifyLost && waitedAt == null) {
                waitedAt = SiteCapture.capture().orElse(null);
            }
            openWaits.add(new OpenWait(thread, guard, notifies, lastNotifyLost, lost, backEdge, helper));
            return true;
        }

        /**
         * The thread's wait ended in {@code InterruptedException} (#1501): it was cancelled, not
         * woken, so it is dropped unjudged, whatever it was waiting for. A loop around it is left
         * by the throw, which is why no back-edge would ever confirm it.
         */
        synchronized void interrupted(Thread thread) {
            for (int i = openWaits.size() - 1; i >= 0; i--) {
                if (openWaits.get(i).thread.equals(thread)) {
                    openWaits.remove(i);
                    return;
                }
            }
        }

        /**
         * The thread's caller branched on the timeout of the timed wait it just woke from, such as
         * {@code if (!ready.await(..)) return;} inside its predicate loop (#1501). Like a back-edge,
         * that confirms the observed wait as a loop's: the caller decided for itself how to end it.
         */
        synchronized void timeoutHandled(Thread thread, long epoch) {
            loopBackEdge(thread, epoch);
        }

        synchronized void wokeUp(Thread thread, long epoch) {
            for (int i = openWaits.size() - 1; i >= 0; i--) {
                OpenWait wait = openWaits.get(i);
                if (wait.thread.equals(thread)) { // Thread keeps Object's identity equals
                    openWaits.remove(i);
                    boolean missed = wait.missedItsSignal(notifies);
                    if (wait.guard == Guard.GUARDED || wait.guard == Guard.UNGUARDED) {
                        if (missed) {
                            unsignalledWaits++; // the caller declared it: nothing left to confirm
                        }
                        return;
                    }
                    PendingWait replaced = pendingWaits.put(thread,
                            new PendingWait(missed, wait.loopObserved, epoch,
                                    wait.guard == Guard.OBSERVED, wait.helper));
                    if (replaced != null) { // waitStarted settled it already; kept for safety
                        settle(replaced, replaced.confirmedWithoutAnotherWait());
                    }
                    return;
                }
            }
            // A wakeup with no wait recorded by this thread matches nothing and changes nothing.
        }

        /**
         * Only the thread's own next events after a wakeup, in the same round, can confirm the wait
         * as a loop's: a check that finds the predicate satisfied (the loop exits), or a check that
         * finds it unsatisfied followed by another wait (the back-edge, settled in
         * {@link #waitStarted}). A check in a later round is that round's own test, and an
         * explicit {@code recordWait(monitor, false)} never became pending.
         */
        synchronized void predicateChecked(Thread thread, boolean satisfied, long epoch) {
            PendingWait pending = pendingWaits.get(thread);
            if (pending == null) {
                return; // a test before this thread's wait, or after its wait was settled
            }
            if (pending.epoch != epoch) {
                pendingWaits.remove(thread);
                settle(pending, pending.confirmedWithoutAnotherWait());
            } else if (satisfied) {
                pendingWaits.remove(thread);
                settle(pending, true);
            } else {
                pending.checkedUnsatisfied = true;
            }
        }

        /**
         * The thread reached a backward jump enclosing a woven wait (#694). Only a wait the agent
         * saw, woken in this round, is confirmed: a recorded wait keeps the #656 reading.
         */
        synchronized void loopBackEdge(Thread thread, long epoch) {
            PendingWait pending = pendingWaits.get(thread);
            if (pending != null && pending.observed && (pending.epoch == epoch || pending.helper)) {
                pendingWaits.remove(thread);
                settle(pending, true);
            }
        }

        synchronized void notified(Thread thread, boolean observed) {
            if (observed) {
                if (recordedNotifies.remove(thread)) {
                    return; // the body recorded this notify just before making it
                }
            } else {
                recordedNotifies.add(thread);
            }
            // A loop does not signal between its wakeup and its re-test: the body has moved on.
            PendingWait pending = pendingWaits.remove(thread);
            if (pending != null) {
                settle(pending, pending.confirmedWithoutAnotherWait());
            }
            notifies++;
            lastNotifyLost = openWaits.isEmpty();
            if (lastNotifyLost) {
                notifiesWithNoWaiter++;
            }
        }

        /** Settles every woken wait from a round before {@code epoch}: nothing can confirm it now. */
        synchronized void closeRoundsBefore(long epoch) {
            recordedNotifies.clear();
            lostBeforeThisRound = notifiesWithNoWaiter;
            for (Iterator<Map.Entry<Thread, PendingWait>> it = pendingWaits.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<Thread, PendingWait> entry = it.next();
                PendingWait pending = entry.getValue();
                if (pending.epoch < epoch && leftBehind(entry.getKey(), pending)) {
                    it.remove();
                    settle(pending, pending.confirmedWithoutAnotherWait());
                }
            }
        }

        /**
         * {@return whether {@code thread} can no longer confirm {@code wait} as a loop's} A worker
         * has finished its round when this is asked. A thread the run handed work to (#1339) may
         * still be on its way to the back-edge, so it counts only once it has ended or waits in
         * its pool for the next task.
         */
        private static boolean leftBehind(Thread thread, PendingWait wait) {
            return !wait.helper || !thread.isAlive() || ReentrantLockDetector.idleInAPool(thread);
        }

        /** Folds a wait that can no longer change into the count; must hold the monitor. */
        private void settle(PendingWait wait, boolean confirmedLoop) {
            if (!confirmedLoop && wait.missedItsSignal) {
                unsignalledWaits++;
            }
        }

        synchronized int retainedWaits() {
            return openWaits.size() + pendingWaits.size() + openLoops.size();
        }

        synchronized void describeInto(List<String> findings, Map<String, SiteCapture.Site> sites,
                                       String waitWord, String signalWord) {
            int ended = unsignalledWaits;
            for (Map.Entry<Thread, PendingWait> entry : pendingWaits.entrySet()) {
                PendingWait wait = entry.getValue();
                if (wait.missedItsSignal && !wait.confirmedWithoutAnotherWait()
                        && leftBehind(entry.getKey(), wait)) {
                    ended++;
                }
            }
            int stillWaiting = 0;
            for (OpenWait wait : openWaits) {
                // A helper thread still waiting may be signalled after the run (#1339).
                if (!wait.helper && wait.missedItsSignal(notifies)) {
                    stillWaiting++;
                }
            }
            if (ended + stillWaiting > 0) {
                String finding = String.format(
                        "%s: %d %s(s) began after a %s no thread was waiting for and received "
                                + "no %s of their own (%d ended unsignalled, %d still waiting; "
                                + "%d of %d %s call(s) found no waiter) — SIGNAL LOST, "
                                + "potential indefinite wait!",
                        label, ended + stillWaiting, waitWord, signalWord, signalWord, ended,
                        stillWaiting, notifiesWithNoWaiter, notifies, signalWord);
                findings.add(finding);
                if (waitedAt != null) {
                    sites.putIfAbsent(finding, waitedAt);
                }
            }
        }
    }

    /** Keyed by the condition name ({@link String}) or by the monitor's {@link IdentityKey}. */
    private final Map<Object, ConditionState> conditions = new ConcurrentHashMap<>();
    /** What a finding calls the wait, {@code wait} or {@code await}. */
    private final String waitWord;
    /** What a finding calls the signal, {@code notify} or {@code signal}. */
    private final String signalWord;

    /** Creates a detector for monitors, worded with {@code wait} and {@code notify}. */
    public MissedSignalDetector() {
        this("wait", "notify");
    }

    /**
     * Creates a detector whose findings use other words for the wait and the signal, for
     * {@link ConditionVariableDetector}'s woven {@code Condition} path (#1255), which judges an
     * await by the same rule.
     */
    MissedSignalDetector(String waitWord, String signalWord) {
        this(waitWord, signalWord, DRAIN_STALLED_AFTER);
    }

    /** Creates a detector that calls a counted drain abandoned after {@code drainStalledAfter} (#1950). */
    MissedSignalDetector(Duration drainStalledAfter) {
        this(drainStalledAfter, DRAIN_PASS_DEFERRAL_LIMIT);
    }

    /** As {@link #MissedSignalDetector(Duration)}, with its own pass deferral limit (#2148). */
    MissedSignalDetector(Duration drainStalledAfter, Duration passDeferralLimit) {
        this("wait", "notify", drainStalledAfter, passDeferralLimit);
    }

    private MissedSignalDetector(String waitWord, String signalWord, Duration drainStalledAfter) {
        this(waitWord, signalWord, drainStalledAfter, DRAIN_PASS_DEFERRAL_LIMIT);
    }

    private MissedSignalDetector(String waitWord, String signalWord, Duration drainStalledAfter,
            Duration passDeferralLimit) {
        this.waitWord = waitWord;
        this.signalWord = signalWord;
        this.drainStalledAfterNanos = drainStalledAfter.toNanos();
        this.drainPassDeferralLimitNanos = passDeferralLimit.toNanos();
        followDrains();
    }

    /** Arms the add and schedule hooks, which record nothing until a run has this detector. */
    private static void followDrains() {
        drainsFollowed = true;
    }
    /** Bumped at the start of every invocation round; read on the recording threads. */
    private final AtomicLong invocationEpoch = new AtomicLong();

    // ---- #2046: a stop flag overwritten before any other thread saw it ----------------------

    /** The most objects whose flags a round follows; past it a new object's flags are not followed. */
    static final int MAX_FLAG_OWNERS = 1024;
    /**
     * How often the clearing thread must read the flag back {@code false} before the clear counts as
     * a lost stop: twice is a loop waiting for the flag to change, once is a check such as
     * {@code isRunning()} after a {@code stop()} that cleared a flag before the loop it stops read it.
     */
    private static final int POLLED = 2;

    /** Set once any thread of any run set a followed flag, so a read before that costs one volatile read. */
    private static volatile boolean anyFlagSet;

    /** Whether each {@code declaringClass.field} of a class is a {@code boolean}, read once by reflection. */
    private static final ClassValue<Map<String, Boolean>> BOOLEAN_FIELDS = new ClassValue<>() {
        @Override
        protected Map<String, Boolean> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>();
        }
    };

    /**
     * One followed {@code boolean} field of one object. Changed under its own monitor; the three
     * volatile fields are also read without it, so a read that concerns no outstanding set or
     * candidate clear returns without locking.
     */
    private static final class Flag {
        /** The thread whose set is outstanding (not yet cleared), 0 when none is. */
        volatile long setterId;
        String setterName = "";
        /** The clock of the outstanding set's first store: a clear whose clock knows it is a restart. */
        HappensBefore.@Nullable Stamp setAt;
        /** Whether a thread other than the setter read it {@code true} since the outstanding set began. */
        volatile boolean seen;
        /** The thread whose clear of an unseen set is a candidate lost stop, 0 when none is. */
        volatile long clearerId;
        /** How often that thread read the flag back {@code false} since the clear. */
        int clearerReads;
        String clearerName = "";
        /** That thread, for its stack when the round ends (#2261); dropped with the round's flags. */
        @Nullable Thread clearer;
        /** The method that made that thread's first read back of {@code false}, the frame above the hooks (#2261). */
        SiteCapture.@Nullable Site readAt;
        SiteCapture.@Nullable Site clearedAt;

        /** {@return the finding this flag's candidate clear makes, or {@code null}}; holding its monitor. */
        @Nullable String lostStop(String field) {
            if (clearerId == 0 || clearerReads < POLLED) {
                return null;
            }
            return String.format(Locale.ROOT,
                    "%s set true by thread '%s' was set false by thread '%s' before any other thread read it,"
                            + " with nothing ordering the two, and '%s' then kept reading it false: the stop was lost",
                    shortField(field), setterName, clearerName, clearerName);
        }

        /**
         * {@return the clearing thread when the candidate rests on a single read of a stop-named field,
         * so its stack decides it (#2261), or {@code null}}; holding its monitor
         */
        @Nullable Thread readOnce(String field) {
            return clearerId != 0 && clearerReads < POLLED && readAt != null
                    && namesAStop(field) ? clearer : null;
        }

        /** {@return the finding for a single read whose method is still running}; holding its monitor. */
        String blockedStop(String field, SiteCapture.Site read) {
            return String.format(Locale.ROOT,
                    "%s set true by thread '%s' was set false by thread '%s' before any other thread read it,"
                            + " with nothing ordering the two, and '%s' read it false in %s.%s and was still"
                            + " inside it when its round ended: the stop was lost",
                    shortField(field), setterName, clearerName, clearerName, simpleName(read.className()),
                    read.methodName());
        }
    }

    /** Flags set this round, by owner and then by field. */
    private final Map<IdentityKey, Map<String, Flag>> flags = new ConcurrentHashMap<>();
    /** One finding per field, keyed by {@code declaringClass.name}, in the order found. */
    private final Map<String, String> lostFlags = new ConcurrentHashMap<>();
    /** Where each lost flag was cleared, keyed as {@link #lostFlags}. */
    private final Map<String, SiteCapture.Site> clearedAt = new ConcurrentHashMap<>();

    /** Opens the gate the clear and read hooks check first; static, like {@link #followDrains()}. */
    private static void followFlags() {
        anyFlagSet = true;
    }

    /** {@return whether some thread set a followed flag}; the guard a woven volatile read checks first. */
    public static boolean anyFlagSet() {
        return anyFlagSet;
    }

    /**
     * A woven store of {@code 0} or {@code 1} to a volatile field of {@code owner} (#2046).
     *
     * <p>On a {@code boolean} field, a store of {@code true} starts an outstanding set, remembering the
     * setter and its clock; a further set while one is outstanding keeps it, and whether it was seen.
     * A store of {@code false} by another thread, before any thread but the setter read {@code true}
     * and with no happens-before from the set, overwrote a signal nobody received: it becomes a
     * candidate. A candidate whose clearing thread reads the flag back {@code false} at least twice
     * (its run loop testing its stop flag, {@link #agentFlagLoaded}), or, on a field named like a stop
     * ({@link #namesAStop}), once in a method it is still inside when the round ends (a loop blocked
     * in {@code accept}, #2261), and that no later set by any thread and no read of {@code true} by the
     * clearing thread cancels, is reported when the round ends or at analysis. That is the
     * run loop that clears its stop flag as it starts: Thrift's {@code preServe} sets
     * {@code stopped_ = false} and Angus Mail's {@code IdleManager.select} sets {@code die = false}, so
     * a {@code stop()} that ran first is undone and the loop never ends. Not reported: a clear ordered
     * after the set (the clearing thread was started or joined after it, or took the set's value
     * through a latch, a queue or a volatile or atomic read of a later write; a monitor or lock alone
     * is no edge), which is a restart; the setter's own clear; a clear whose thread reads the flag back
     * at most once and has left the method that cleared it by the end of the round, such as a
     * {@code stop()} checking {@code isRunning()} after clearing a flag the loop never read; and a
     * clear in a later round.
     *
     * @param owner the object whose field was written, or the declaring class for a static field
     * @param set   whether the store wrote {@code true}
     * @param field the field, {@code declaringClass.name}
     * @since 1.17.0
     */
    public void agentFlagStored(@Nullable Object owner, boolean set, String field) {
        if (owner == null || field == null || (!set && (!anyFlagSet || flags.isEmpty()))
                || !isBooleanField(owner, field)) {
            return;
        }
        Flag flag = flag(owner, field, set);
        if (flag == null) {
            return;
        }
        Thread thread = Thread.currentThread();
        boolean candidate;
        synchronized (flag) {
            candidate = set ? setOutstanding(flag, thread) : clearUnlessSeen(flag, thread);
        }
        if (set && !anyFlagSet) {
            followFlags();
        }
        if (candidate) { // where the clear was made, captured outside the monitor
            SiteCapture.Site site = SiteCapture.capture().orElse(null);
            synchronized (flag) {
                if (flag.clearerId == thread.threadId()) {
                    flag.clearedAt = site;
                }
            }
        }
    }

    /** Records a set of {@code flag} by {@code thread}; holding its monitor. {@return false} */
    private static boolean setOutstanding(Flag flag, Thread thread) {
        flag.clearerId = 0; // any candidate clear is cancelled: this stop may yet reach the loop
        if (flag.setterId == 0) { // a fresh signal; a set while one is outstanding keeps it, seen or not
            flag.setterId = thread.threadId();
            flag.setterName = thread.getName();
            flag.setAt = HappensBefore.current();
            flag.seen = false;
        }
        return false;
    }

    /** {@return whether {@code thread}'s clear of {@code flag} is a candidate lost stop}; holding its monitor. */
    private static boolean clearUnlessSeen(Flag flag, Thread thread) {
        long setter = flag.setterId;
        flag.setterId = 0;
        if (setter == 0 || flag.seen
                || HappensBefore.ordered(setter, flag.setAt, thread.threadId(), HappensBefore.current())) {
            return false; // nothing outstanding, seen, the setter's own clear, or a restart that knows of it
        }
        flag.clearerId = thread.threadId();
        flag.clearerReads = 0;
        flag.clearerName = thread.getName();
        flag.clearer = thread;
        flag.readAt = null;
        flag.clearedAt = null;
        return true;
    }

    /**
     * A woven read of a volatile {@code boolean} field (#2046). A thread other than the setter
     * reading {@code true} saw the flag, so a later clear loses nothing. The thread whose clear is a
     * candidate counts its reads of {@code false}; its read of {@code true} cancels the candidate,
     * since a stop reached it after all.
     *
     * @param owner the object whose field was read, or the declaring class for a static field
     * @param set   whether the read returned {@code true}
     * @param field the field, {@code declaringClass.name}
     * @since 1.17.0
     */
    public void agentFlagLoaded(@Nullable Object owner, boolean set, String field) {
        if (!anyFlagSet || owner == null || field == null || flags.isEmpty()) {
            return;
        }
        Map<String, Flag> fields = flags.get(IdentityKey.lookup(owner));
        Flag flag = fields == null ? null : fields.get(field);
        if (flag == null) {
            return;
        }
        long me = Thread.currentThread().threadId();
        // Without the monitor first: most reads concern no outstanding set and no candidate.
        boolean seeing = set && !flag.seen && flag.setterId != 0 && flag.setterId != me;
        if (!seeing && flag.clearerId != me) {
            return;
        }
        boolean firstRead = false;
        synchronized (flag) {
            if (set && flag.setterId != 0 && flag.setterId != me) {
                flag.seen = true;
            }
            if (flag.clearerId == me) {
                if (set) {
                    flag.clearerId = 0;
                } else {
                    flag.clearerReads++;
                    firstRead = flag.clearerReads == 1;
                }
            }
        }
        if (firstRead && namesAStop(field)) { // where the loop tests its flag, for #2261; outside the monitor
            SiteCapture.Site read = hookCaller();
            synchronized (flag) {
                if (flag.clearerId == me && flag.readAt == null) {
                    flag.readAt = read;
                }
            }
        }
    }

    /** Field-name words that say {@code true} means stop, for the single-read path (#2261). */
    private static final String[] STOP_WORDS = {
        "stop", "shutdown", "close", "die", "dead", "cancel", "terminat", "quit", "exit", "abort", "kill", "halt",
    };

    /**
     * {@return whether the simple name of {@code field} says that {@code true} stops something}
     * A single read before blocking is also what a correct wake-up loop does after clearing its
     * {@code wakeup} or {@code dirty} flag and draining the work that set it, so only a field named
     * like a stop is confirmed on one read; two reads confirm any {@code boolean} (#2261).
     */
    static boolean namesAStop(String field) {
        String name = field.substring(field.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        for (String word : STOP_WORDS) {
            if (name.contains(word)) {
                return true;
            }
        }
        return false;
    }

    /** Walks the calling thread's stack for {@link #hookCaller()}. */
    private static final StackWalker HOOK_WALKER = StackWalker.getInstance();

    /**
     * {@return the frame that made the read, the first one above the library's hooks, or {@code null}}
     * Not {@link SiteCapture#capture()}, which also skips user classes named like a monitor or a
     * validator and would name their caller, whose method may still be running (#2261).
     */
    private static SiteCapture.@Nullable Site hookCaller() {
        return HOOK_WALKER.walk(frames -> frames
                .dropWhile(frame -> isHookFrame(frame.getClassName()))
                .findFirst()
                .map(SiteCapture.Site::of)
                .orElse(null));
    }

    /** {@return whether {@code className} is one of the classes a woven read passes through to get here} */
    private static boolean isHookFrame(String className) {
        return isClassOrNested(className, MissedSignalDetector.class.getName())
                || isClassOrNested(className, "se.deversity.asynctest.AgentConcurrencyUtilHooks")
                || isClassOrNested(className, "se.deversity.asynctest.telemetry.TelemetryRegistry");
    }

    /** {@return whether {@code className} is {@code outer} or a class nested in it}; a test named after it is neither */
    private static boolean isClassOrNested(String className, String outer) {
        return className.startsWith(outer)
                && (className.length() == outer.length() || className.charAt(outer.length()) == '$');
    }

    /** Moves every confirmed candidate of the round into the findings; on the runner thread or at analysis. */
    private void settleFlags() {
        for (Map<String, Flag> fields : flags.values()) {
            for (Map.Entry<String, Flag> entry : fields.entrySet()) {
                Flag flag = entry.getValue();
                String finding;
                SiteCapture.Site site;
                Thread readOnce;
                SiteCapture.Site read;
                synchronized (flag) {
                    finding = flag.lostStop(entry.getKey());
                    site = flag.clearedAt;
                    readOnce = finding == null ? flag.readOnce(entry.getKey()) : null;
                    read = flag.readAt;
                }
                if (readOnce != null && read != null && stillInside(readOnce, read)) {
                    synchronized (flag) { // a loop that tested its flag once and blocked (#2261)
                        // Only if nothing cancelled it while the stack was read, unlocked.
                        if (flag.readOnce(entry.getKey()) == readOnce && read.equals(flag.readAt)) { // NOPMD CompareObjectsWithEquals - this very thread
                            finding = flag.blockedStop(entry.getKey(), read);
                        }
                    }
                }
                if (finding != null && lostFlags.putIfAbsent(entry.getKey(), finding) == null && site != null) {
                    clearedAt.put(entry.getKey(), site);
                }
            }
        }
    }

    /**
     * {@return whether {@code thread} is alive and runs, somewhere on its stack, the method that made
     * {@code site}} A loop that tested its stop flag once and then blocked (in {@code accept},
     * {@code take}) is still inside the method that made that test when its round ends; a
     * {@code stop()} that checked {@code isRunning()} once has returned from it (#2261). The match is
     * by class and method name, so an overload or another activation of the same method counts too.
     * Read on the runner thread or at analysis.
     */
    private static boolean stillInside(Thread thread, SiteCapture.Site site) {
        if (!thread.isAlive()) {
            return false;
        }
        StackTraceElement[] stack;
        try {
            stack = thread.getStackTrace();
        } catch (RuntimeException e) { // NOPMD - a stack we may not read decides nothing
            return false;
        }
        for (StackTraceElement frame : stack) {
            if (frame.getClassName().equals(site.className()) && frame.getMethodName().equals(site.methodName())) {
                return true;
            }
        }
        return false;
    }

    /** {@return {@code className} without its package} */
    private static String simpleName(String className) {
        return className.substring(className.lastIndexOf('.') + 1);
    }

    /** {@return the state of {@code owner}'s {@code field}, created only for a set, never past the cap} */
    private @Nullable Flag flag(Object owner, String field, boolean set) {
        Map<String, Flag> fields = flags.get(IdentityKey.lookup(owner));
        if (fields == null) {
            if (!set || flags.size() >= MAX_FLAG_OWNERS) {
                return null;
            }
            fields = flags.computeIfAbsent(new IdentityKey(owner), k -> new ConcurrentHashMap<>(2));
        }
        Flag flag = fields.get(field);
        return flag != null || !set ? flag : fields.computeIfAbsent(field, f -> new Flag());
    }

    /** {@return {@code declaringClass.name} with the class's simple name} */
    private static String shortField(String field) {
        int dot = field.lastIndexOf('.');
        int start = field.lastIndexOf('.', dot - 1) + 1;
        String simple = field.substring(start);
        int nested = simple.lastIndexOf('$', simple.indexOf('.'));
        return nested < 0 ? simple : simple.substring(nested + 1);
    }

    /**
     * {@return whether {@code field} of {@code owner}'s class, or of the class itself for a static
     * field, is declared {@code boolean}} The JVM stores a {@code boolean} as an {@code int}, so the
     * woven hook cannot tell; the answer is cached per class and field.
     */
    private static boolean isBooleanField(Object owner, String field) {
        Class<?> type = owner instanceof Class<?> c ? c : owner.getClass();
        Map<String, Boolean> known = BOOLEAN_FIELDS.get(type);
        Boolean answer = known.get(field); // the hit path allocates nothing
        return answer != null ? answer : known.computeIfAbsent(field, name -> declaredBoolean(type, name));
    }

    private static boolean declaredBoolean(Class<?> type, String field) {
        int dot = field.lastIndexOf('.');
        if (dot <= 0) {
            return false;
        }
        String declaring = field.substring(0, dot);
        String name = field.substring(dot + 1);
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            if (c.getName().equals(declaring)) {
                try {
                    return c.getDeclaredField(name).getType() == boolean.class;
                } catch (NoSuchFieldException | RuntimeException | LinkageError e) { // NOPMD - no flag we can name
                    // A field typed with a class missing at run time fails the lookup with a
                    // NoClassDefFoundError; the hook runs inside the user's store and must not throw.
                    return false;
                }
            }
        }
        return false;
    }

    // ---- Public API --------------------------------------------------------

    /**
     * Internal: called at the start of each invocation round. A predicate check confirms only a
     * wait from its own round, so a pooled worker's {@code if (!ready)} in the next round does not
     * read as a re-test of the wait it made in this one; every woken wait of the closed round is
     * settled into a count here, so memory does not grow with the number of waits (#656).
     *
     * @since 1.12.1
     */
    @Override
    public void markInvocationStart() {
        long epoch = invocationEpoch.incrementAndGet();
        if (!flags.isEmpty()) {
            settleFlags(); // the round's workers have finished: its candidates are final (#2046)
            flags.clear(); // and the harness orders rounds: a later round's clear is a restart
        }
        if (conditions.isEmpty()) {
            return;
        }
        for (ConditionState state : conditions.values()) {
            state.closeRoundsBefore(epoch);
        }
    }

    /**
     * Records that the calling thread is about to call {@code wait()} on the
     * named condition.  Call this while already holding the associated monitor.
     *
     * <p>Every monitor recorded under the same name shares one history; prefer
     * {@link #recordWait(Object)}.
     *
     * @param conditionName a stable logical name for the condition, e.g. {@code "dataReady"}
     */
    public void recordWait(String conditionName) {
        if (conditionName == null) return;
        byName(conditionName).waitStarted(Thread.currentThread(), Guard.UNKNOWN, invocationEpoch.get());
    }

    /**
     * Records that the calling thread is about to call {@code wait()} on {@code monitor}.
     * State is keyed by the monitor's identity, so distinct monitors never share a history.
     *
     * <p>This form does not say whether the wait is predicate-guarded, so it is decided on the
     * notify just before it; prefer {@link #recordWait(Object, boolean)}.
     *
     * @param monitor the object whose {@code wait()} is about to be called
     * @since 1.12.1
     */
    public void recordWait(Object monitor) {
        if (monitor == null) return;
        byMonitor(monitor).waitStarted(Thread.currentThread(), Guard.UNKNOWN, invocationEpoch.get());
    }

    /**
     * Records that the calling thread is about to call {@code wait()} on {@code monitor}, and
     * whether that wait sits in a loop that re-tests a state predicate under the monitor
     * ({@code while (!ready) monitor.wait(...)}).
     *
     * <p>A {@code guarded} wait is never reported by this detector: its loop re-tests the state a
     * lost notify would have changed, so the notify it did not see cannot strand it, and a guarded
     * timed wait that runs out is how a polling consumer ends. An unguarded wait is reported when
     * any earlier notify on the monitor found nobody waiting and no notify arrives while it waits;
     * a later notify consumed by another waiter does not give back the one that was lost.
     *
     * @param monitor the object whose {@code wait()} is about to be called
     * @param guarded {@code true} when the wait is inside a loop re-testing its predicate
     * @since 1.12.1
     */
    public void recordWait(Object monitor, boolean guarded) {
        if (monitor == null) return;
        byMonitor(monitor).waitStarted(Thread.currentThread(),
                guarded ? Guard.GUARDED : Guard.UNGUARDED, invocationEpoch.get());
    }

    /**
     * Marks the start of a loop that re-tests a state predicate around waits on {@code monitor},
     * on the calling thread: call it before {@code while (!ready)}, and
     * {@link #recordLoopEnd(Object)} after the loop, in a {@code finally} (#669).
     *
     * <p>The mark is the loop's back-edge, which the other recorded calls do not carry. Once any
     * thread has marked a loop on a monitor, every wait on it recorded without a {@code guarded}
     * flag is decided by the marks: a wait while its thread is inside a marked loop on the monitor
     * is guarded and never reported, and a wait outside every mark is judged as unguarded, like
     * {@link #recordWait(Object, boolean) recordWait(monitor, false)}, whatever predicate checks
     * surround it. So {@code if (!ready) wait()} followed later by a check that finds {@code ready}
     * true, and two consecutive {@code if (!ready) wait()} blocks, are reported after a lost notify
     * where the marked loop stays silent. A monitor with no mark keeps the
     * {@link #recordPredicateCheck(Object, boolean)} reading, and so does a wait recorded before the
     * monitor's first mark. An explicit {@code guarded} flag is never overridden.
     *
     * <pre>{@code
     * synchronized (monitor) {
     *     detector.recordLoopStart(monitor);
     *     try {
     *         while (!ready) {
     *             detector.recordWait(monitor);
     *             monitor.wait(100);
     *             detector.recordWakeup(monitor);
     *         }
     *     } finally {
     *         detector.recordLoopEnd(monitor);
     *     }
     * }
     * }</pre>
     *
     * <p>Loops nest: a thread is inside a marked loop until it records as many ends as starts. A
     * start left unclosed keeps that thread's later waits on the monitor guarded, which errs towards
     * silence.
     *
     * @param monitor the object whose {@code wait()} the loop calls; {@code null} is ignored
     * @since 1.12.2
     */
    public void recordLoopStart(Object monitor) {
        if (monitor == null) return;
        byMonitor(monitor).loopStarted(Thread.currentThread());
    }

    /**
     * Marks the end of a loop the calling thread started with {@link #recordLoopStart(Object)} on
     * {@code monitor} (#669). An end with no matching start changes nothing.
     *
     * @param monitor the same monitor passed to {@link #recordLoopStart(Object)}; {@code null} is
     *                ignored
     * @since 1.12.2
     */
    public void recordLoopEnd(Object monitor) {
        if (monitor == null) return;
        byMonitor(monitor).loopEnded(Thread.currentThread());
    }

    /**
     * Records that the calling thread returned from {@code wait()} (either via
     * a signal or a spurious wakeup / timeout). It closes the most recent wait
     * this thread recorded on the condition; a wakeup from a thread with no
     * recorded wait is ignored.
     *
     * @param conditionName the same name passed to {@link #recordWait(String)}
     */
    public void recordWakeup(String conditionName) {
        if (conditionName == null) return;
        byName(conditionName).wokeUp(Thread.currentThread(), invocationEpoch.get());
    }

    /**
     * Records that the calling thread returned from {@code wait()} on {@code monitor}.
     *
     * @param monitor the same monitor passed to {@link #recordWait(Object)}
     * @since 1.12.1
     */
    public void recordWakeup(Object monitor) {
        if (monitor == null) return;
        byMonitor(monitor).wokeUp(Thread.currentThread(), invocationEpoch.get());
    }

    /**
     * Records that the calling thread evaluated the condition's state predicate, as a
     * {@code while (!ready)} loop does before its first wait and after every wakeup. Record every
     * evaluation, with its outcome.
     *
     * <p>A wait recorded without a {@code guarded} flag is confirmed as a loop's only by its own
     * thread's next events on the condition in the same invocation round (#656): a check that
     * finds the predicate satisfied right after the wakeup (the loop exits), or a check that finds
     * it unsatisfied followed by another wait (the loop's back-edge). A wait reached through such a
     * back-edge is also confirmed when its last check finds the predicate unsatisfied and no wait
     * follows, which is how a bounded poll gives up. A notify by the same thread, a wait with no
     * check before it, or the end of the round closes the window, and the wait is judged by the
     * #586 rule. It never overrides a wait recorded with an explicit {@code guarded} flag.
     *
     * @param conditionName the name of the condition
     * @param satisfied {@code true} if the predicate held, so the loop would exit
     * @since 1.12.1
     */
    public void recordPredicateCheck(String conditionName, boolean satisfied) {
        if (conditionName == null) return;
        byName(conditionName).predicateChecked(Thread.currentThread(), satisfied, invocationEpoch.get());
    }

    /**
     * Records that the calling thread evaluated the monitor's state predicate; see
     * {@link #recordPredicateCheck(String, boolean)} for what confirms a wait as a loop's and what
     * stays indistinguishable (#635, #656). It never overrides a wait recorded with
     * {@link #recordWait(Object, boolean)}.
     *
     * @param monitor the monitor object
     * @param satisfied {@code true} if the predicate held, so the loop would exit
     * @since 1.12.1
     */
    public void recordPredicateCheck(Object monitor, boolean satisfied) {
        if (monitor == null) return;
        byMonitor(monitor).predicateChecked(Thread.currentThread(), satisfied, invocationEpoch.get());
    }

    /**
     * Records a {@code notify()} call on the named condition. A notify that finds
     * no waiter is remembered, and becomes a finding only if a later wait receives
     * no notify of its own.
     *
     * @param conditionName the name of the condition being signalled
     */
    public void recordNotify(String conditionName) {
        if (conditionName == null) return;
        byName(conditionName).notified(Thread.currentThread(), false);
    }

    /**
     * Records a {@code notify()} call on {@code monitor}.
     *
     * @param monitor the object whose {@code notify()} is being called
     * @since 1.12.1
     */
    public void recordNotify(Object monitor) {
        if (monitor == null) return;
        byMonitor(monitor).notified(Thread.currentThread(), false);
    }

    /**
     * Records a {@code notifyAll()} call on the named condition; see {@link #recordNotify(String)}.
     *
     * @param conditionName the name of the condition being signalled
     */
    public void recordNotifyAll(String conditionName) {
        recordNotify(conditionName);
    }

    /**
     * Records a {@code notifyAll()} call on {@code monitor}; see {@link #recordNotify(Object)}.
     *
     * @param monitor the object whose {@code notifyAll()} is being called
     * @since 1.12.1
     */
    public void recordNotifyAll(Object monitor) {
        recordNotify(monitor);
    }

    /**
     * Internal: called by the agent's hook before a woven {@code wait} on {@code monitor}, while
     * the monitor is held (#694). The wait is a loop's when its thread reaches the enclosing
     * back-edge after waking ({@link #recordObservedLoopBackEdge()}), and is judged like
     * {@link #recordWait(Object, boolean) recordWait(monitor, false)} otherwise. When the calling
     * thread already has a wait recorded and open on the monitor, the body recorded this one
     * itself: nothing is added, and the caller must not record a wakeup either.
     *
     * @param monitor the object whose {@code wait} is about to be called; {@code null} is ignored
     * @return whether the wait was taken, so that {@link #recordObservedWakeup(Object)} is owed
     * @since 1.12.2
     */
    public boolean recordObservedWait(Object monitor) {
        return recordObservedWait(monitor, false);
    }

    /**
     * Internal: {@link #recordObservedWait(Object)} for a caller that may be a thread the run
     * handed work to and not one of its workers (#1339). Such a thread may outlive the run: its
     * wait is not judged while it is still waiting, and once woken only when the thread has
     * ended or idles in its pool without having reached the loop's back-edge, in whichever round
     * that back-edge comes.
     *
     * @param monitor the object whose {@code wait} is about to be called; {@code null} is ignored
     * @param helper  whether the calling thread is not a worker of the run
     * @return whether the wait was taken, so that {@link #recordObservedWakeup(Object)} is owed
     * @since 1.14.3
     */
    public boolean recordObservedWait(Object monitor, boolean helper) {
        return monitor != null && byMonitor(monitor).waitStarted(Thread.currentThread(),
                Guard.OBSERVED, invocationEpoch.get(), helper);
    }

    /**
     * Internal: called by the agent's hook after a woven {@code wait} returned or threw, for a
     * wait {@link #recordObservedWait(Object)} took (#694).
     *
     * @param monitor the same monitor passed to {@link #recordObservedWait(Object)}
     * @since 1.12.2
     */
    public void recordObservedWakeup(Object monitor) {
        recordWakeup(monitor);
    }

    /**
     * Internal: called by the agent's hook instead of {@link #recordObservedWakeup(Object)} when a
     * woven {@code wait} that {@link #recordObservedWait(Object)} took ended in
     * {@code InterruptedException} (#1501). The wait was cancelled rather than woken, so it is
     * dropped unjudged: {@code while (!ready) wait()} left by the throw never reaches the
     * back-edge that would have confirmed it.
     *
     * @param monitor the same monitor passed to {@link #recordObservedWait(Object)}
     * @since 1.15.0
     */
    public void recordObservedWaitInterrupted(Object monitor) {
        if (monitor == null) return;
        byMonitor(monitor).interrupted(Thread.currentThread());
    }

    /**
     * Internal: called by the agent's hook when the caller of a woven timed wait on
     * {@code monitor} branched on its timeout at once, {@code if (!ready.await(..)) return;}
     * inside a predicate loop (#1501). It confirms the calling thread's observed wait on that
     * monitor, woken in this round, as a loop's, as {@link #recordObservedLoopBackEdge()} does.
     *
     * @param monitor the monitor or condition the timed wait was on; {@code null} is ignored
     * @since 1.15.0
     */
    public void recordObservedTimeoutHandled(Object monitor) {
        if (monitor == null) return;
        byMonitor(monitor).timeoutHandled(Thread.currentThread(), invocationEpoch.get());
    }

    /**
     * Internal: called by the agent's hook before a woven {@code notify} or {@code notifyAll} on
     * {@code monitor}, while the monitor is held (#694). A notify the calling thread recorded
     * itself earlier in the round, with no woven notify since, is this one and is not counted
     * again.
     *
     * @param monitor the object being notified; {@code null} is ignored
     * @since 1.12.2
     */
    public void recordObservedNotify(Object monitor) {
        if (monitor == null) return;
        byMonitor(monitor).notified(Thread.currentThread(), true);
    }

    /**
     * Internal: called by the agent's hook at a backward jump that encloses a woven wait, which is
     * the loop's back-edge (#694). It confirms the calling thread's observed waits woken in this
     * round as a loop's; it changes nothing for a wait the body recorded.
     *
     * @since 1.12.2
     */
    public void recordObservedLoopBackEdge() {
        if (conditions.isEmpty()) {
            return;
        }
        Thread thread = Thread.currentThread();
        long epoch = invocationEpoch.get();
        for (ConditionState state : conditions.values()) {
            state.loopBackEdge(thread, epoch);
        }
    }


    // ---- Drains that gave up with work counted (#1950) ---------------------

    /** How long a counted drain must go untouched before the analysis calls it abandoned. */
    static final Duration DRAIN_STALLED_AFTER = Duration.ofSeconds(2);
    /** At most this many counters are followed at once; past it the least recently active is let go. */
    static final int MAX_DRAIN_GATES = 64;
    /** The longest delay a re-arming drain is trusted to wait out (#2105), so no sum overflows. */
    static final long MAX_DEFERRAL_NANOS = java.util.concurrent.TimeUnit.MINUTES.toNanos(10);

    /**
     * The shortest delay a re-arm counts with (#2148 re-review): below it, half the delay cannot tell
     * the next pass from a second schedule of the same pass, so such a schedule only defers.
     */
    static final long MIN_RE_ARM_NANOS = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(1);
    /**
     * How far past a gate's last take or add from 0 a re-arm from inside one of its passes defers
     * it (#2148), the stall threshold itself. Such a re-arm is matched by its class, and a timeout or
     * heartbeat declared in the drain's class matches too; the bound keeps one, rescheduling itself,
     * from hiding an abandoned drain for more than one stall period, so it is reported 4 s after its
     * last take rather than 2 s. A correct drain backing off for longer than this with nothing taken
     * is reported too, as every such drain was before #2148: a false negative costs more here.
     */
    static final Duration DRAIN_PASS_DEFERRAL_LIMIT = DRAIN_STALLED_AFTER;
    /** The counters whose add from 0 was followed by a schedule; replaced whole, read lock-free. */
    private static volatile List<DrainGate> drainGates = List.of();
    private static final Object DRAIN_GATES_LOCK = new Object();
    /** Set when a run first has this detector; until then the add and schedule hooks record nothing. */
    private static volatile boolean drainsFollowed;
    /**
     * Per thread, the counter of its last add until its next add or schedule: slot 0 when that add
     * found the counter at 0, slot 1 when it found more; slots 2 and 3, slots 0 and 1 set aside while
     * a schedule call runs, put back if the call throws. A counter is an {@code AtomicInteger}, or the
     * object whose {@code int} field an {@code AtomicIntegerFieldUpdater} moved (#2105), whose updater
     * then sits four slots further on, so remembering an add allocates nothing. Held strongly until
     * the thread's next add or schedule, so an idle pool thread keeps the object of its last add, a
     * whole operator for a field counter, alive until then: one per thread. A JDK array, so a
     * long-lived thread does not keep this library's class loader alive.
     */
    private static final ThreadLocal<Object[]> LAST_ADD = ThreadLocal.withInitial(() -> new Object[8]);
    /** Where {@link #LAST_ADD} keeps the updater of the counter in a slot. */
    private static final int UPDATER = 4;

    /**
     * Per thread, the weak reference of the gate it took from since it last added to a gated
     * counter, scheduled a gated task or made a delayed schedule, and, for a take made in a
     * drain pass the JDK's own executors run, until that pass ends (#2148, see
     * {@link #agentPassEnded}); a delayed re-arm of the drain defers that gate (#2105 review). Weak, as the gate holds it, so this slot does not keep a
     * counter, or the class loader of a counter subclass, alive; {@link #LAST_ADD} still holds the
     * counter of an add until the thread's next add or schedule.
     */
    private static final ThreadLocal<Object[]> TAKEN_FROM = ThreadLocal.withInitial(() -> new Object[1]);

    /** {@return the class whose frame runs {@code task}: the declaring class of a lambda or method reference} */
    private static String taskClass(Runnable task) {
        String name = task.getClass().getName();
        int lambda = name.indexOf("$$Lambda");
        return lambda < 0 ? name : name.substring(0, lambda);
    }

    /**
     * One work-in-progress counter: an {@code AtomicInteger} or {@code AtomicLong}, or an {@code int}
     * or {@code long} field an {@code AtomicIntegerFieldUpdater} or {@code AtomicLongFieldUpdater}
     * moves (#2105), that a producer adds to and that
     * schedules a drain only when the add found it at 0. Held weakly, so an object the run dropped
     * is not kept alive by the detector. Written from any thread without a lock: each field is
     * read on its own, and a stale read only shifts a time by one add.
     *
     * <p>What the hooks pass around for a gate (a handed task's, a re-arm's, a take window's) is its
     * token: the {@code AtomicInteger} or {@code AtomicLong} itself, which every caller already holds,
     * or for a field the gate, since an object and an updater are two things.
     */
    private static final class DrainGate {
        /** The {@code AtomicInteger} or {@code AtomicLong}, or the object whose field {@link #updater} moves. */
        final WeakReference<Object> counter;
        /**
         * The {@code AtomicIntegerFieldUpdater} or {@code AtomicLongFieldUpdater} of a field counter,
         * or {@code null} for an {@code AtomicInteger} or {@code AtomicLong} (#2105).
         */
        final @Nullable Object updater;
        /**
         * The weak reference to this gate's token, set once before the gate is published: the
         * counter's own for an {@code AtomicInteger}, one to this gate for a field.
         */
        WeakReference<Object> tokenRef;
        final String task;
        final String taskClass;
        /** The task itself, which a re-arm of anything but a lambda must be (#2105 review). */
        final WeakReference<Runnable> taskRef;
        final boolean lambda;
        final String executor;
        final SiteCapture.@Nullable Site scheduledAt;
        final AtomicInteger addsSinceTake = new AtomicInteger();
        /**
         * Re-arms of the drain from inside its passes since its last take or add from 0 (#2148): a
         * delayed schedule of a task of its class, at least {@link #MIN_RE_ARM_NANOS} out, counted
         * only once the earliest re-arm since the last counted one is half way due, so the timers one
         * pass schedules are one re-arm in whatever order it schedules them. Two or more, and the
         * drain is cycling. Moved under {@link #reArmLock}; reset without it on progress.
         */
        final AtomicInteger reArmsSinceProgress = new AtomicInteger();
        /** Guards the re-arm count's increment and the two marks below, so two passes on a pool count one cycle once. */
        private final Object reArmLock = new Object();
        /** From when the next re-arm counts: half way to the earliest re-arm since the last counted one. */
        private long nextReArmCountNanos;
        /** When the earliest re-arm since the last counted one is due: the drain still cycles while this is recent. */
        private long lastReArmUntilNanos;
        volatile boolean evicted;
        /** Not a work-in-progress counter after all: see {@link #taken} and {@link #agentTaskScheduled}. */
        volatile boolean disqualified;
        volatile boolean everTaken;
        volatile boolean takerChecked;
        volatile long lastTakeNanos;
        volatile int lastTakeLeft;
        volatile long openedNanos;
        volatile long activeNanos;
        /** Until when the drain waits out a delayed schedule of its own task (#2105): no stall before. */
        volatile long deferredUntilNanos;
        private static final AtomicLongFieldUpdater<DrainGate> DEFERRED_UNTIL =
                AtomicLongFieldUpdater.newUpdater(DrainGate.class, "deferredUntilNanos");
        /**
         * Until when a re-arm from inside one of the drain's passes defers it (#2148); bounded at
         * judgement by the run's pass deferral limit past the last take or add from 0.
         */
        volatile long passDeferredUntilNanos;
        /** Whether an executor that may not be handed a wrapper was given the drain: see {@link #agentPassUnseen}. */
        volatile boolean passUnseen;
        private static final AtomicLongFieldUpdater<DrainGate> PASS_DEFERRED_UNTIL =
                AtomicLongFieldUpdater.newUpdater(DrainGate.class, "passDeferredUntilNanos");

        DrainGate(Object counter, @Nullable Object updater, Executor executor, Runnable task) {
            this.counter = new WeakReference<>(counter);
            this.updater = updater;
            this.tokenRef = this.counter;
            this.taskRef = new WeakReference<>(task);
            this.taskClass = taskClass(task);
            this.lambda = !taskClass.equals(task.getClass().getName());
            String simple = taskClass.substring(taskClass.lastIndexOf('.') + 1);
            this.task = lambda ? "a lambda in " + simple : simple;
            this.executor = executor.getClass().getSimpleName().isEmpty()
                    ? executor.getClass().getName() : executor.getClass().getSimpleName();
            this.scheduledAt = SiteCapture.capture().orElse(null);
            this.openedNanos = System.nanoTime();
            this.activeNanos = openedNanos;
            this.deferredUntilNanos = openedNanos;
            this.passDeferredUntilNanos = openedNanos;
        }

        /** {@return a gate for {@code counter}, its token reference set} */
        static DrainGate open(Object counter, @Nullable Object updater, Executor executor,
                Runnable task) {
            DrainGate gate = new DrainGate(counter, updater, executor, task);
            if (updater != null) {
                gate.tokenRef = new WeakReference<>(gate);
            }
            return gate;
        }

        /** {@return the value of {@code live}, this gate's counter} */
        int value(Object live) {
            return counterValue(live, updater);
        }

        /** {@return what a finding calls this gate's counter} */
        String counterName(Object live) {
            if (updater == null) {
                return live instanceof AtomicLong ? "the AtomicLong" : "the AtomicInteger";
            }
            String owner = live.getClass().getSimpleName().isEmpty() ? live.getClass().getName()
                    : live.getClass().getSimpleName();
            return updater instanceof AtomicLongFieldUpdater
                    ? "the long field of " + owner + " that an AtomicLongFieldUpdater moves"
                    : "the int field of " + owner + " that an AtomicIntegerFieldUpdater moves";
        }

        /** The drain's own task was scheduled to run {@code delayNanos} from now (#2105). */
        void deferred(long delayNanos) {
            long until = System.nanoTime() + Math.max(0, Math.min(delayNanos, MAX_DEFERRAL_NANOS));
            long was;
            do {
                was = deferredUntilNanos;
                if (until - was <= 0) {
                    return;
                }
            } while (!DEFERRED_UNTIL.compareAndSet(this, was, until));
        }

        /** A task of the drain's class was scheduled {@code delayNanos} from now inside one of its passes (#2148). */
        void passDeferred(long delayNanos, boolean fromAPass) {
            long now = System.nanoTime();
            long delay = Math.max(0, Math.min(delayNanos, MAX_DEFERRAL_NANOS));
            long until = now + delay;
            if (fromAPass && delay >= MIN_RE_ARM_NANOS) {
                long half = now + delay / 2;
                synchronized (reArmLock) {
                    // Counted once the earliest re-arm since the last counted one is half way due: the
                    // drain came back and re-armed. A later timer of the same pass only moves the marks in.
                    if (reArmsSinceProgress.get() == 0 || now - nextReArmCountNanos >= 0) {
                        reArmsSinceProgress.incrementAndGet();
                        nextReArmCountNanos = half;
                        lastReArmUntilNanos = until;
                    } else {
                        if (half - nextReArmCountNanos < 0) {
                            nextReArmCountNanos = half;
                        }
                        if (until - lastReArmUntilNanos < 0) {
                            lastReArmUntilNanos = until;
                        }
                    }
                }
            }
            long was;
            do {
                was = passDeferredUntilNanos;
                if (until - was <= 0) {
                    return;
                }
            } while (!PASS_DEFERRED_UNTIL.compareAndSet(this, was, until));
        }

        /** {@return whether {@code task} is this gate's own task object} */
        @SuppressWarnings("ReferenceEquality") // the task's identity is the point
        boolean isOwn(Runnable task) {
            return taskRef.get() == task; // NOPMD CompareObjectsWithEquals - identity is the point
        }

        /**
         * {@return whether {@code task} is declared in this gate's task class}: the class itself, or
         * a lambda or method reference written in it. Compares without building a name.
         */
        boolean declares(Runnable task) {
            String name = task.getClass().getName();
            return name.startsWith(taskClass)
                    && (name.length() == taskClass.length() || name.startsWith("$$Lambda", taskClass.length()));
        }

        /** An add that found the counter at 0: the drain is owed from now. */
        void opened() {
            addsSinceTake.incrementAndGet();
            reArmsSinceProgress.set(0);
            long now = System.nanoTime();
            openedNanos = now;
            activeNanos = now;
        }

        /**
         * A negative add: the drain taking work off. The first one must come from inside the task:
         * a gauge or a subscriber count taken off elsewhere is not a drain's counter.
         */
        void taken(int left) {
            if (!takerChecked) {
                takerChecked = true;
                if (!runsHere(Thread.currentThread().getStackTrace())) {
                    disqualified = true;
                }
            }
            long now = System.nanoTime();
            lastTakeLeft = left;
            lastTakeNanos = now;
            activeNanos = now;
            everTaken = true;
            addsSinceTake.set(0);
            reArmsSinceProgress.set(0);
        }

        /** Whether a stack is inside the task: its {@code run}, or any frame of a lambda's class. */
        boolean runsHere(StackTraceElement[] stack) {
            for (StackTraceElement frame : stack) {
                if (frame.getClassName().equals(taskClass) && (lambda || "run".equals(frame.getMethodName()))) {
                    return true;
                }
            }
            return false;
        }

        /**
         * {@return how many times the drain re-armed itself, when it kept doing so past the pass
         * deferral limit, else 0} (#2148): at least twice since its last progress, from inside its
         * passes, each once the earliest before it was half way due, the latest due past the point the limit cuts the
         * deferral at and no longer ago than the stall period or the limit, so a drain that gave up is
         * abandoned again. A drain backing off and a heartbeat of its class beside an abandoned drain
         * both read this way.
         */
        int keptReArming(long now, long stalledAfterNanos, long passLimitNanos) {
            int reArms;
            long latest;
            synchronized (reArmLock) {
                reArms = reArmsSinceProgress.get();
                latest = lastReArmUntilNanos;
            }
            long progress = Math.max(lastTakeNanos, openedNanos);
            boolean keeps = reArms >= 2 && latest - (progress + passLimitNanos) > 0
                    && now - latest < Math.max(stalledAfterNanos, passLimitNanos);
            return keeps ? reArms : 0;
        }

        /** {@return the finding, or {@code null} while the counter is drained, unjudged or still being drained} */
        @Nullable String describe(long now, long stalledAfterNanos, long passLimitNanos,
                Supplier<Collection<StackTraceElement[]>> stacks, int reArms) {
            Object live = counter.get();
            if (live == null || evicted || disqualified || !everTaken) {
                return null;
            }
            int counted = value(live);
            long progress = Math.max(lastTakeNanos, openedNanos);
            long untouched = now - progress;
            // A re-arm from inside a pass defers at most passLimitNanos past the last progress (#2148).
            long passUntil = passDeferredUntilNanos;
            if (passUntil - (progress + passLimitNanos) > 0) {
                passUntil = progress + passLimitNanos;
            }
            long until = passUntil - deferredUntilNanos > 0 ? passUntil : deferredUntilNanos;
            long idle = Math.min(untouched, now - until);
            if (counted <= 0 || idle < stalledAfterNanos) {
                return null;
            }
            for (StackTraceElement[] stack : stacks.get()) {
                if (runsHere(stack)) {
                    return null;
                }
            }
            if (reArms > 0) {
                return String.format(Locale.ROOT,
                        "%s kept re-arming itself without taking: %s that schedules it on %s only when an add"
                                + " finds it at 0 holds %d, the last take from it left %d, nothing has taken from it"
                                + " for %.1f s, and a task of its class was scheduled again from inside its passes"
                                + " %d times since",
                        task, counterName(live), executor, counted, lastTakeLeft, untouched / 1e9, reArms);
            }
            return String.format(Locale.ROOT,
                    "%s stopped draining with work still counted: %s that schedules it on %s"
                            + " only when an add finds it at 0 holds %d, the last take from it left %d, nothing"
                            + " has taken from it for %.1f s and no thread is running it, and the %d adds since"
                            + " the last take scheduled nothing",
                    task, counterName(live), executor, counted, lastTakeLeft, untouched / 1e9, addsSinceTake.get());
        }
    }

    /** Every other live thread's stack, read once and only when a counted drain needs it. */
    private static final class AllStacks implements Supplier<Collection<StackTraceElement[]>> {
        private @Nullable Collection<StackTraceElement[]> stacks;

        @Override
        @SuppressWarnings("ReferenceEquality") // the analysing thread itself, not an equal one
        public Collection<StackTraceElement[]> get() {
            Collection<StackTraceElement[]> read = stacks;
            if (read == null) {
                Thread analysing = Thread.currentThread();
                List<StackTraceElement[]> others = new ArrayList<>();
                for (Map.Entry<Thread, StackTraceElement[]> entry : Thread.getAllStackTraces().entrySet()) {
                    if (entry.getKey() != analysing) { // NOPMD CompareObjectsWithEquals - this very thread
                        others.add(entry.getValue());
                    }
                }
                read = others;
                stacks = read;
            }
            return read;
        }
    }

    /** How long this run's analysis waits before calling a counted drain abandoned. */
    private final long drainStalledAfterNanos;
    /** See {@link #DRAIN_PASS_DEFERRAL_LIMIT}. */
    final long drainPassDeferralLimitNanos; // package-private: the default is pinned by a test
    /** The counters this run's threads added to: only those are judged here. */
    private final Set<DrainGate> watchedDrains = ConcurrentHashMap.newKeySet();

    /**
     * {@return the gate of {@code counter} and {@code updater}}, the updater {@code null} for an
     * {@code AtomicInteger} or {@code AtomicLong}
     */
    @SuppressWarnings("ReferenceEquality") // the counter's identity is the key, not its value
    private static @Nullable DrainGate drainGate(List<DrainGate> gates, Object counter,
            @Nullable Object updater) {
        for (int i = 0; i < gates.size(); i++) { // NOPMD ForLoopCanBeForeach - no iterator on every add
            DrainGate gate = gates.get(i);
            if (gate.counter.get() == counter && gate.updater == updater) { // NOPMD CompareObjectsWithEquals - identity is the key
                return gate;
            }
        }
        return null;
    }

    /** {@return the gate {@code token} stands for: an {@code AtomicInteger} or {@code AtomicLong} counter's, or the gate itself} */
    @SuppressWarnings("ReferenceEquality") // a gate is its own token
    private static @Nullable DrainGate drainGateOf(List<DrainGate> gates, @Nullable Object token) {
        if (token instanceof DrainGate own) {
            for (int i = 0; i < gates.size(); i++) { // NOPMD ForLoopCanBeForeach - no iterator per lookup
                if (gates.get(i) == own) { // NOPMD CompareObjectsWithEquals - identity is the key
                    return own;
                }
            }
            return null;
        }
        return token == null ? null : drainGate(gates, token, null);
    }

    /**
     * {@return the token of {@code gate}}: its {@code AtomicInteger} or {@code AtomicLong} while that
     * is alive, else {@code null}; a field gate is its own token, held as long as the gate is.
     */
    private static @Nullable Object token(DrainGate gate) {
        return gate.tokenRef.get();
    }

    /**
     * A woven add to an {@code AtomicInteger} (#1950), from any thread: the add is remembered on
     * the thread for the schedule that may follow it, and on a counter already known to gate a
     * drain, an add that finds 0 owes a drain and a negative add is the drain taking work off.
     *
     * @param counter  the woven call's receiver; its identity keys the gate
     * @param previous its value before the add
     * @param delta    what was added
     * @return whether a positive add landed on a gated counter, which the run of the calling
     *         thread should then {@linkplain #agentWatch watch}
     */
    public static boolean agentCounterAdded(AtomicInteger counter, int previous, int delta) {
        return drainsFollowed && added(counter, null, previous, delta) != null;
    }

    /**
     * {@link #agentCounterAdded} for an {@code int} field an {@code AtomicIntegerFieldUpdater} moves
     * (#2105), as Reactor's operators keep their {@code WIP}: the counter is the object and the
     * updater together, so two counter fields of one object are two counters.
     *
     * @param receiver the object whose field the woven call moved
     * @param updater  the updater the call site invoked
     * @param previous the field's value before the add
     * @param delta    what was added
     * @return the token of the gate a positive add landed on, which the run of the calling thread
     *         should then {@linkplain #agentWatch watch}, or {@code null}
     */
    public static @Nullable Object agentUpdaterAdded(Object receiver, AtomicIntegerFieldUpdater<?> updater,
            int previous, int delta) {
        if (!drainsFollowed) {
            return null;
        }
        DrainGate gate = added(receiver, updater, previous, delta);
        return gate == null ? null : token(gate);
    }

    /**
     * {@link #agentCounterAdded} for an {@code AtomicLong} counter (#2105). A gate reads a
     * {@code long} counter's value clamped to the {@code int} range: what it judges is whether
     * work is counted, and a finding prints the count.
     *
     * @param counter  the woven call's receiver; its identity keys the gate
     * @param previous its value before the add
     * @param delta    what was added
     * @return whether a positive add landed on a gated counter, which the run of the calling
     *         thread should then {@linkplain #agentWatch watch}
     */
    public static boolean agentLongCounterAdded(AtomicLong counter, long previous, long delta) {
        return drainsFollowed && addedLong(counter, null, previous, delta) != null;
    }

    /**
     * {@link #agentUpdaterAdded} for a {@code long} field an {@code AtomicLongFieldUpdater} moves (#2105).
     *
     * @param receiver the object whose field the woven call moved
     * @param updater  the updater the call site invoked
     * @param previous the field's value before the add
     * @param delta    what was added
     * @return the token of the gate a positive add landed on, or {@code null}
     */
    public static @Nullable Object agentLongUpdaterAdded(Object receiver, AtomicLongFieldUpdater<?> updater,
            long previous, long delta) {
        if (!drainsFollowed) {
            return null;
        }
        DrainGate gate = addedLong(receiver, updater, previous, delta);
        return gate == null ? null : token(gate);
    }

    /**
     * {@link #agentCounterSwapped} for an {@code AtomicLong} counter (#2105).
     *
     * @param counter  the woven call's receiver
     * @param previous its value before the swap
     * @param next     the value it stored
     * @return whether a raise landed on a gated counter, which the run of the calling thread
     *         should then {@linkplain #agentWatch watch}
     */
    public static boolean agentLongCounterSwapped(AtomicLong counter, long previous, long next) {
        return drainsFollowed
                && moved(counter, null, clamped(previous), Long.compare(next, previous), clamped(next)) != null;
    }

    /**
     * {@link #agentUpdaterSwapped} for a {@code long} field an {@code AtomicLongFieldUpdater} moves (#2105).
     *
     * @param receiver the object whose field the woven call moved
     * @param updater  the updater the call site invoked
     * @param previous the field's value before the swap
     * @param next     the value it stored
     * @return the token of the gate a raise landed on, or {@code null}
     */
    public static @Nullable Object agentLongUpdaterSwapped(Object receiver, AtomicLongFieldUpdater<?> updater,
            long previous, long next) {
        if (!drainsFollowed) {
            return null;
        }
        DrainGate gate = moved(receiver, updater, clamped(previous), Long.compare(next, previous), clamped(next));
        return gate == null ? null : token(gate);
    }

    /** An add, remembered on the thread for the schedule that may follow it, then applied to its gate. */
    private static @Nullable DrainGate added(Object counter, @Nullable Object updater, int previous, int delta) {
        remember(counter, updater, previous <= 0, delta);
        return moved(counter, updater, previous, Integer.signum(delta), previous + delta);
    }

    /** {@link #added} for a {@code long} counter, read through its value clamped to the {@code int} range. */
    private static @Nullable DrainGate addedLong(Object counter, @Nullable Object updater, long previous, long delta) {
        remember(counter, updater, previous <= 0, Long.signum(delta));
        return moved(counter, updater, clamped(previous), Long.signum(delta), clamped(previous + delta));
    }

    /** Remembers an add on the calling thread: one from 0 for the schedule that may follow, one above 0 as counted. */
    private static void remember(Object counter, @Nullable Object updater, boolean fromNothing, long delta) {
        Object[] last = LAST_ADD.get();
        boolean fromZero = delta > 0 && fromNothing;
        last[0] = fromZero ? counter : null;
        last[UPDATER] = fromZero ? updater : null;
        boolean counted = delta > 0 && !fromZero;
        last[1] = counted ? counter : null;
        last[1 + UPDATER] = counted ? updater : null;
    }

    /** {@return {@code value} clamped to the {@code int} range}, the view a gate has of a {@code long} counter */
    private static int clamped(long value) {
        if (value > Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        return value < Integer.MIN_VALUE ? Integer.MIN_VALUE : (int) value;
    }

    /**
     * {@return the value of {@code counter}}: an {@code AtomicInteger} or {@code AtomicLong}, or the
     * field {@code updater} moves; a {@code long} clamped, and 0 for a slot moved without its updater.
     */
    @SuppressWarnings("unchecked") // an updater moves the field of any object it was built for
    private static int counterValue(Object counter, @Nullable Object updater) {
        if (updater instanceof AtomicIntegerFieldUpdater<?> ints) {
            return ((AtomicIntegerFieldUpdater<Object>) ints).get(counter);
        }
        if (updater instanceof AtomicLongFieldUpdater<?> longs) {
            return clamped(((AtomicLongFieldUpdater<Object>) longs).get(counter));
        }
        if (counter instanceof AtomicInteger ints) {
            return ints.get();
        }
        return counter instanceof AtomicLong longs ? clamped(longs.get()) : 0;
    }

    /**
     * A woven swap, update or store of an {@code AtomicInteger} that landed and changed its value
     * (#2105), read as the add it made, but only on a counter an add form already gates: a swap never opens
     * a gate and is never remembered for the schedule after it. Swaps are how a state machine moves
     * (NEW, SCHEDULED, RUNNING, DONE), a flag, a spin lock or a one-shot guard, none of which owes
     * a drain, and a swap remembered as the last add would hide the add from 0 on another counter
     * that the schedule after it really answers. On a gate, a swap above the value it found is an
     * add, one below it the drain taking work off, as for an add form.
     *
     * @param counter  the woven call's receiver
     * @param previous its value before the swap; for a store, which returns none, the value its
     *                 hook read just before it, which an add landing in between makes stale
     * @param next     the value it stored, compared with {@code previous} rather than subtracted,
     *                 so a swap to a sentinel such as {@code Integer.MIN_VALUE} keeps its direction
     * @return whether a raise landed on a gated counter, which the run of the calling thread
     *         should then {@linkplain #agentWatch watch}
     */
    public static boolean agentCounterSwapped(AtomicInteger counter, int previous, int next) {
        return drainsFollowed && moved(counter, null, previous, Integer.compare(next, previous), next) != null;
    }

    /**
     * {@link #agentCounterSwapped} for an {@code int} field an {@code AtomicIntegerFieldUpdater}
     * moves (#2105).
     *
     * @param receiver the object whose field the woven call moved
     * @param updater  the updater the call site invoked
     * @param previous the field's value before the swap
     * @param next     the value it stored
     * @return the token of the gate a raise landed on, or {@code null}
     */
    public static @Nullable Object agentUpdaterSwapped(Object receiver, AtomicIntegerFieldUpdater<?> updater,
            int previous, int next) {
        if (!drainsFollowed) {
            return null;
        }
        DrainGate gate = moved(receiver, updater, previous, Integer.compare(next, previous), next);
        return gate == null ? null : token(gate);
    }

    /**
     * {@return the gate of {@code counter}, when a raise landed on one}: an add or a swap that moved
     * it from {@code previous} to {@code left}, up when {@code direction} is positive and down when
     * negative, applied to its gate if it has one.
     */
    private static @Nullable DrainGate moved(Object counter, @Nullable Object updater,
            int previous, int direction, int left) {
        List<DrainGate> gates = drainGates;
        if (gates.isEmpty()) {
            return null;
        }
        DrainGate gate = drainGate(gates, counter, updater);
        if (gate == null) {
            return null;
        }
        if (direction > 0) {
            TAKEN_FROM.get()[0] = null; // a pass that publishes to a gate is no longer re-arming
            if (previous <= 0) {
                gate.opened();
            } else {
                gate.addsSinceTake.incrementAndGet();
            }
            return gate;
        }
        if (direction < 0) {
            gate.taken(left);
            TAKEN_FROM.get()[0] = gate.tokenRef;
        }
        return null;
    }

    /**
     * A woven {@code Executor.execute}, {@code submit(Runnable)} or immediate {@code schedule}
     * (#1950, #2105): right after the calling thread's add found a
     * counter at 0, the counter gates this task, the work-in-progress drain. Right after an add
     * that found it above 0, a schedule of the same task means the counter counts tasks in flight,
     * not work a drain owes, and the counter is no gate.
     *
     * @param executor the receiver of the woven call; a finding names its class
     * @param task     the task scheduled
     * @return the counter the schedule was gated by, which the run of the calling thread should
     *         then {@linkplain #agentWatch watch}, or {@code null}
     */
    public static @Nullable AtomicInteger agentTaskScheduled(Executor executor, Runnable task) {
        // A field counter's gate opens too but has no AtomicInteger to return: agentTaskGated has its token.
        return agentTaskGated(executor, task) instanceof AtomicInteger counter ? counter : null;
    }

    /**
     * {@return the token of the gate the schedule answers, or {@code null}}: {@link
     * #agentTaskScheduled} for any counter (#2105). The token is the {@code AtomicInteger} or
     * {@code AtomicLong} itself, or a gate's own for a field an updater moves, and is what {@link
     * #agentWatch(Object)} and {@link #agentScheduleRefused(Object)} take.
     *
     * @param executor the executor the task is handed to
     * @param task     the task handed over
     */
    public static @Nullable Object agentTaskGated(Executor executor, Runnable task) {
        if (!drainsFollowed) {
            return null;
        }
        Object[] last = LAST_ADD.get();
        Object opened = last[0];
        Object openedBy = last[UPDATER];
        Object counted = last[1];
        Object countedBy = last[1 + UPDATER];
        last[0] = null;
        last[1] = null;
        last[UPDATER] = null;
        last[1 + UPDATER] = null;
        if (counted != null) {
            DrainGate gate = drainGate(drainGates, counted, countedBy);
            if (gate != null && gate.taskClass.equals(taskClass(task))) {
                gate.disqualified = true;
            }
            return null;
        }
        if (opened == null || counterValue(opened, openedBy) <= 0) {
            return null;
        }
        TAKEN_FROM.get()[0] = null; // a pass that schedules a gated task is no longer re-arming
        DrainGate known = drainGate(drainGates, opened, openedBy);
        if (known != null) {
            return token(known);
        }
        DrainGate fresh = DrainGate.open(opened, openedBy, executor, task); // captures its site outside the lock
        synchronized (DRAIN_GATES_LOCK) {
            known = drainGate(drainGates, opened, openedBy);
            if (known != null) {
                return token(known);
            }
            List<DrainGate> kept = new ArrayList<>(drainGates.size() + 1);
            for (DrainGate gate : drainGates) {
                if (gate.counter.get() != null) {
                    kept.add(gate);
                } else {
                    gate.evicted = true;
                }
            }
            while (kept.size() >= MAX_DRAIN_GATES) {
                DrainGate idlest = kept.get(0);
                for (DrainGate gate : kept) {
                    if (gate.activeNanos - idlest.activeNanos < 0) {
                        idlest = gate;
                    }
                }
                kept.remove(idlest);
                idlest.evicted = true;
            }
            kept.add(fresh);
            drainGates = List.copyOf(kept);
        }
        return token(fresh);
    }

    /**
     * The executor refused the schedule {@link #agentTaskScheduled} just gated (#1950): a gate
     * nothing has taken from yet is let go, so the compensating {@code decrementAndGet} a caller
     * makes in its catch is not read as the drain.
     *
     * @param counter the counter {@link #agentTaskScheduled} returned for the refused call
     */
    public static void agentScheduleRefused(AtomicInteger counter) {
        agentScheduleRefused((Object) counter);
    }

    /**
     * {@link #agentScheduleRefused(AtomicInteger)} for any counter's token (#2105).
     *
     * @param counter the token {@link #agentTaskGated} returned for the refused call
     */
    public static void agentScheduleRefused(Object counter) {
        synchronized (DRAIN_GATES_LOCK) {
            DrainGate gate = drainGateOf(drainGates, counter);
            if (gate == null || gate.everTaken) {
                return;
            }
            gate.evicted = true;
            List<DrainGate> kept = new ArrayList<>(drainGates);
            kept.remove(gate);
            drainGates = List.copyOf(kept);
        }
    }

    /**
     * Judges a gated counter in this run's analysis, because a thread of the run added to it.
     *
     * @param counter a counter the calling thread added to; nothing happens unless it gates a drain
     */
    public void agentWatch(AtomicInteger counter) {
        agentWatch((Object) counter);
    }

    /**
     * {@link #agentWatch(AtomicInteger)} for any counter's token (#2105).
     *
     * @param counter the token of a counter the calling thread added to: the {@code AtomicInteger}, or
     *                what {@link #agentUpdaterAdded} or {@link #agentTaskGated} returned
     */
    public void agentWatch(Object counter) {
        DrainGate gate = drainGateOf(drainGates, counter);
        if (gate != null) {
            watchedDrains.add(gate);
        }
    }

    /**
     * A woven schedule that gates no drain and that the executor accepted (#2105): a
     * {@code Callable} submit or schedule, a periodic schedule, a {@code runAsync} or
     * {@code supplyAsync}, an {@code *Async} stage method, an {@code invokeAll} or {@code invokeAny},
     * or a delayed schedule whose task or unit was {@code null}. It answers the
     * calling thread's last add, so a later {@code execute} on this thread with no add between does
     * not take that add for its own, and opens, judges and withdraws no gate. A call that throws
     * answers nothing: a fallback {@code execute} in its catch is still gated by the add. An
     * {@code invokeAll} or {@code invokeAny} that throws after accepting its tasks (an
     * {@code ExecutionException}, {@code TimeoutException} or {@code InterruptedException}) answers
     * it; an {@code invokeAll} of no tasks, or a timed one whose timeout had already elapsed on
     * {@code AbstractExecutorService}'s own {@code invokeAll} (not {@code ForkJoinPool}'s or the
     * virtual-thread executor's, which hand every task over first), accepted none and does not. A
     * stage method whose executor rejects the task returns a stage the JDK already failed, which the
     * hook reports as a throw instead (#2154).
     */
    public static void agentScheduleAnswered() {
        if (drainsFollowed) {
            Arrays.fill(LAST_ADD.get(), null);
        }
    }

    /**
     * A woven schedule that gates no drain is about to call the executor (#2105 review). The calling
     * thread's last add is set aside for the call, so a task the executor runs inline (a caller-runs
     * policy, a direct executor) cannot take it for its own {@code execute}; {@link
     * #agentScheduleAnswered} drops it once the call returned, {@link #agentScheduleThrew} puts it
     * back. A schedule nested inside the inline task drops the set-aside add with its own.
     */
    public static void agentScheduleCalling() {
        if (drainsFollowed) {
            Object[] last = LAST_ADD.get();
            for (int slot = 0; slot < 2; slot++) {
                last[slot + 2] = last[slot];
                last[slot + 2 + UPDATER] = last[slot + UPDATER];
                last[slot] = null;
                last[slot + UPDATER] = null;
            }
        }
    }

    /**
     * The schedule call {@link #agentScheduleCalling} announced threw (#2105 review): the add set
     * aside is the calling thread's last add again, so a fallback {@code execute} in its catch is
     * gated by it, unless the inline task added since.
     */
    public static void agentScheduleThrew() {
        if (drainsFollowed) {
            Object[] last = LAST_ADD.get();
            for (int slot = 0; slot < 2; slot++) {
                if (last[0] == null && last[1] == null) {
                    last[slot] = last[slot + 2];
                    last[slot + UPDATER] = last[slot + 2 + UPDATER];
                }
            }
            for (int slot = 2; slot < 4; slot++) {
                last[slot] = null;
                last[slot + UPDATER] = null;
            }
        }
    }

    /**
     * A woven one-shot schedule of {@code task} with a positive delay, which the scheduler accepted
     * (#2105). It answers the calling thread's last add as {@link #agentScheduleAnswered} does,
     * since a drain waiting out its delay is on no stack and the stall rule would read it as lost.
     * When the drain is re-arming itself, its gate is not judged stalled until the delay and
     * {@link #DRAIN_STALLED_AFTER} have passed: the gate whose task is this very object, and the gate
     * the calling thread took from since it last added to a gated counter, scheduled a gated task or
     * made a delayed schedule, when {@code task} is declared in that gate's task class (a fresh
     * lambda, method reference or task object made for the re-arm).
     * Any other gate of the same class, a sibling drain, stays judged. A pass that re-arms with a
     * fresh object before it took anything is matched only through the overload that names the
     * pass's gate (#2148), and a delayed schedule of another task of
     * the drain's class after a take, with no add to a gated counter, gated schedule or other delayed
     * schedule between, is taken for a re-arm. Every delayed schedule ends the window.
     *
     * @param task       the task scheduled
     * @param delayNanos the delay before it runs
     */
    public static void agentScheduleDeferred(Runnable task, long delayNanos) {
        agentScheduleDeferred(task, delayNanos, null);
    }

    /** {@return whether the calling thread set an add aside for the schedule call it is in} (#2154) */
    public static boolean agentHasSetAside() {
        if (!drainsFollowed) {
            return false;
        }
        Object[] last = LAST_ADD.get();
        return last[2] != null || last[3] != null;
    }

    /**
     * A pass of a followed drain starts on the calling thread (#2148 review): {@return the take window
     * it finds}, for {@link #agentPassEnded} to put back. A pass at top level starts with none: a
     * window an earlier task left on the thread is no re-arm window inside this pass.
     *
     * @param nested whether the pass runs inside another task the hooks handed or re-armed
     */
    public static @Nullable Object agentPassStarting(boolean nested) {
        if (!drainsFollowed) {
            return null;
        }
        Object[] slot = TAKEN_FROM.get();
        if (!nested) {
            slot[0] = null;
        }
        return slot[0];
    }

    /**
     * A pass of a followed drain ended on the calling thread (#2148 review). A pass at top level ends
     * its take window, so neither what it took nor a window left by an earlier task opens a re-arm
     * window for the next task the thread runs. A pass run inline inside another (a pool worker
     * helping, a caller-runs pool) puts back the window the outer pass had, unless both passes run
     * for one gate and the inner one took from it: that take is the outer drain's progress too.
     *
     * @param before   what {@link #agentPassStarting} returned when this pass started
     * @param nested   whether the pass ran inside another task the hooks handed or re-armed
     * @param sameGate the gate when the outer pass runs for the same one, else {@code null}
     */
    public static void agentPassEnded(@Nullable Object before, boolean nested, @Nullable Object sameGate) {
        if (!drainsFollowed) {
            return;
        }
        Object[] slot = TAKEN_FROM.get();
        if (!nested) {
            slot[0] = null;
        } else if (sameGate == null || !(slot[0] instanceof WeakReference<?> ref && sameGate.equals(ref.get()))) {
            slot[0] = before;
        }
    }

    /** {@return whether any drain gate is open}, so a hook can skip its per-thread lookups when none is */
    public static boolean agentHasGates() {
        return drainsFollowed && !drainGates.isEmpty();
    }

    /**
     * {@return the counter of the gate a schedule of {@code task} hands on, or {@code null}} (#2148):
     * the gate {@code pass} names when {@code task} is declared in its drain's class (see
     * {@link #reArmed}), else the gate the calling thread took from with nothing since when
     * {@code task} is declared in that drain's class, else the gate whose own task {@code task} is.
     * The take window is read, not consumed: the schedule's own answer does that once it returned.
     *
     * @param pass the token of the gate the calling thread's pass runs for, or {@code null}
     * @param task the task being scheduled or executed
     */
    public static @Nullable Object agentReArmedGate(@Nullable Object pass, Runnable task) {
        if (!drainsFollowed) {
            return null;
        }
        if (reArmed(pass, task) != null) {
            return pass;
        }
        List<DrainGate> gates = drainGates;
        if (gates.isEmpty()) {
            return null;
        }
        Object taken = TAKEN_FROM.get()[0] instanceof WeakReference<?> ref ? ref.get() : null;
        DrainGate takenFrom = drainGateOf(gates, taken);
        if (takenFrom != null && takenFrom.declares(task)) {
            return taken;
        }
        for (int i = 0; i < gates.size(); i++) { // NOPMD ForLoopCanBeForeach - no iterator per schedule
            DrainGate gate = gates.get(i);
            Object token = gate.isOwn(task) ? token(gate) : null;
            if (token != null) {
                return token;
            }
        }
        return null;
    }

    /**
     * {@return the gate whose drain {@code pass} runs, when {@code task} is declared in that
     * drain's class, or {@code null}} (#2148): such a delayed schedule re-arms the drain whether or
     * not the pass took anything, as a fresh lambda, method reference or task object made for the
     * re-arm is. Only that drain's gate: a sibling of the same class has a counter of its own. A
     * timeout declared in another class is no re-arm; one declared in the drain's class cannot be
     * told from one, which is why such a deferral is bounded (see {@link #DRAIN_PASS_DEFERRAL_LIMIT}).
     */
    private static @Nullable DrainGate reArmed(@Nullable Object pass, Runnable task) {
        if (!drainsFollowed || pass == null) {
            return null;
        }
        DrainGate gate = drainGateOf(drainGates, pass);
        return gate != null && gate.declares(task) ? gate : null;
    }

    /**
     * As {@link #agentScheduleDeferred(Runnable, long)}, from a thread running a pass of the drain
     * {@code pass} gates: when {@link #reArmed} matches, that gate is deferred too, whether or not
     * the pass took anything, but only up to the run's pass deferral limit past the gate's last
     * take or add from 0 (#2148).
     *
     * @param task       the task scheduled
     * @param delayNanos the delay before it runs
     * @param pass       the token of the gate the calling thread's pass runs for, or {@code null}
     */
    @SuppressWarnings("ReferenceEquality") // a gate, by identity, deferred once
    public static void agentScheduleDeferred(Runnable task, long delayNanos, @Nullable Object pass) {
        if (!drainsFollowed) {
            return;
        }
        Arrays.fill(LAST_ADD.get(), null);
        List<DrainGate> gates = drainGates;
        if (gates.isEmpty()) {
            TAKEN_FROM.get()[0] = null;
            return;
        }
        Object[] takenSlot = TAKEN_FROM.get();
        Object taken = takenSlot[0] instanceof WeakReference<?> ref ? ref.get() : null;
        takenSlot[0] = null;
        DrainGate takenFrom = drainGateOf(gates, taken);
        if (takenFrom != null && takenFrom.declares(task)) {
            takenFrom.deferred(delayNanos);
        }
        DrainGate reArmed = reArmed(pass, task);
        if (reArmed != null) {
            reArmed.passDeferred(delayNanos, true);
        }
        for (int i = 0; i < gates.size(); i++) { // NOPMD ForLoopCanBeForeach - no iterator per schedule
            DrainGate gate = gates.get(i);
            if (gate != takenFrom && gate.isOwn(task)) { // NOPMD CompareObjectsWithEquals - already deferred
                gate.deferred(delayNanos);
            } else if (pass == null && gate.passUnseen && gate.declares(task)) {
                gate.passDeferred(delayNanos, false); // may be its pass, which cannot say so (#2156): no count
            }
        }
    }

    /**
     * A drain was handed, as it is, to an executor that may not be handed a wrapper in its place, such
     * as a Netty event loop or a subclass of the JDK's scheduler (#2156): a pass that runs there cannot
     * say which gate it runs for. A delayed schedule of a task declared in the drain's class, made
     * outside any pass that can, is then taken for this drain's re-arm, up to the same limit past the
     * gate's last take or add from 0. A sibling drain of the class on such an executor is deferred with
     * it, since nothing tells the two apart.
     *
     * @param gate the token of the drain's gate, or {@code null} when the hand-off was no drain's
     * @since 1.17.0
     */
    public static void agentPassUnseen(@Nullable Object gate) {
        DrainGate unseen = drainsFollowed && gate != null ? drainGateOf(drainGates, gate) : null;
        if (unseen != null) {
            unseen.passUnseen = true;
        }
    }

    /** {@return how many counters are followed}; for the memory-bound test. */
    static int drainGates() {
        return drainGates.size();
    }

    /** {@return whether {@code counter} gates a drain}; for tests that must not depend on other gates. */
    static boolean gates(AtomicInteger counter) {
        return drainGate(drainGates, counter, null) != null;
    }

    /** {@return whether {@code receiver}'s field that {@code updater} moves gates a drain}; for tests. */
    static boolean gates(Object receiver, AtomicIntegerFieldUpdater<?> updater) {
        return drainGate(drainGates, receiver, updater) != null;
    }

    // ---- Analysis ----------------------------------------------------------

    /**
     * Analyses recorded signal/wait data and returns a report of conditions
     * that suffered missed signals.
     *
     * @return the findings this detector collected during the run
     */
    public MissedSignalReport analyze() {
        MissedSignalReport report = new MissedSignalReport();
        for (ConditionState state : conditions.values()) {
            state.describeInto(report.missedConditions, report.waitedAt, waitWord, signalWord);
        }
        long now = System.nanoTime();
        Supplier<Collection<StackTraceElement[]>> allStacks = new AllStacks();
        for (DrainGate gate : watchedDrains) {
            int reArms = gate.keptReArming(now, drainStalledAfterNanos, drainPassDeferralLimitNanos);
            String finding = gate.describe(now, drainStalledAfterNanos, drainPassDeferralLimitNanos, allStacks,
                    reArms);
            if (finding != null) {
                (reArms > 0 ? report.reArmingDrains : report.abandonedDrains).add(finding);
                if (gate.scheduledAt != null) {
                    report.scheduledAt.put(finding, gate.scheduledAt);
                }
            }
        }
        settleFlags();
        for (Map.Entry<String, String> lost : lostFlags.entrySet()) {
            report.lostFlags.add(lost.getValue());
            SiteCapture.Site site = clearedAt.get(lost.getKey());
            if (site != null) {
                report.clearedAt.put(lost.getValue(), site);
            }
        }
        report.fillStructuredViolations();
        return DetectorFailurePolicy.checkedReport(this, report);
    }

    // ---- Internal ----------------------------------------------------------

    /**
     * {@return the findings {@link #analyze()} would report, for a detector that embeds this one}
     *
     * @param waitedAt receives, for each finding, where its first wait after a lost signal was made
     */
    List<String> lostSignals(Map<String, SiteCapture.Site> waitedAt) {
        List<String> findings = new ArrayList<>();
        for (ConditionState state : conditions.values()) {
            state.describeInto(findings, waitedAt, waitWord, signalWord);
        }
        return findings;
    }

    /** {@return how many wait records all conditions still hold}; for the memory-bound test. */
    int retainedWaits() {
        int retained = 0;
        for (ConditionState state : conditions.values()) {
            retained += state.retainedWaits();
        }
        return retained;
    }

    private ConditionState byName(String conditionName) {
        return conditions.computeIfAbsent(conditionName, name -> new ConditionState((String) name));
    }

    private ConditionState byMonitor(Object monitor) {
        return conditions.computeIfAbsent(new IdentityKey(monitor),
                key -> new ConditionState(key.toString()));
    }

    // ---- Report ------------------------------------------------------------

    /**
     * Report produced by {@link #analyze()}.
     */
    public static class MissedSignalReport {

        final List<String> missedConditions = new ArrayList<>();
        /** Where the first wait of each finding was made, after a lost notify (#1727). */
        final Map<String, SiteCapture.Site> waitedAt = new HashMap<>();
        /** Drains that returned with work still counted and were never scheduled again (#1950). */
        final List<String> abandonedDrains = new ArrayList<>();
        /**
         * Drains that kept re-arming themselves without taking past the pass deferral limit (#2148):
         * a back-off waiting on something other than its counter, or a heartbeat of the drain's class
         * beside a drain that was abandoned. Ranked below a lost wake-up.
         */
        final List<String> reArmingDrains = new ArrayList<>();
        /** Where each abandoned or re-arming drain was first scheduled from. */
        final Map<String, SiteCapture.Site> scheduledAt = new HashMap<>();
        /** Stop flags another thread cleared before any thread read them set (#2046). */
        final List<String> lostFlags = new ArrayList<>();
        /** Where each lost flag was cleared. */
        final Map<String, SiteCapture.Site> clearedAt = new HashMap<>();

        /**
         * Returns {@code true} when at least one condition suffered a missed signal.
         *
         * @return {@code true} when this detector recorded something worth reporting
         */
        public boolean hasIssues() {
            return !missedConditions.isEmpty() || !abandonedDrains.isEmpty() || !reArmingDrains.isEmpty()
                    || !lostFlags.isEmpty();
        }

        /** The findings as Violations, at the severity the text resolved to (#801). */
        public final List<Violation> structuredViolations = new ArrayList<>();

        /** Adds a Violation per finding, worded as its text line (#801); called once before the report is returned. */
        void fillStructuredViolations() {
            if (!hasIssues()) {
                return;
            }
            // The severity the failOn gate read from this text before #801: a marker in it,
            // else the value DetectorDefaultSeverity declared for the detector.
            IssueSeverity severity = IssueSeverity.markedIn(toString()).orElse(IssueSeverity.CRITICAL);
            for (String entry : missedConditions) {
                SiteCapture.Site site = waitedAt.get(entry);
                structuredViolations.add(new Violation("MissedSignal", severity,
                        entry, site == null ? List.of() : List.of(site), Map.of(), Instant.now()));
            }
            for (String entry : abandonedDrains) {
                SiteCapture.Site site = scheduledAt.get(entry);
                structuredViolations.add(new Violation("MissedSignal", severity,
                        entry, site == null ? List.of() : List.of(site), Map.of(), Instant.now()));
            }
            for (String entry : lostFlags) { // a loop that never sees its stop hangs or spins: HIGH
                SiteCapture.Site site = clearedAt.get(entry);
                structuredViolations.add(new Violation("MissedSignal", IssueSeverity.HIGH,
                        entry, site == null ? List.of() : List.of(site), Map.of(), Instant.now()));
            }
            for (String entry : reArmingDrains) { // a back-off may be correct: never ranked as a lost wake-up
                SiteCapture.Site site = scheduledAt.get(entry);
                structuredViolations.add(new Violation("MissedSignal", IssueSeverity.MEDIUM,
                        entry, site == null ? List.of() : List.of(site), Map.of(), Instant.now()));
            }
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder("MISSED SIGNAL ISSUES DETECTED:\n");

            if (!missedConditions.isEmpty()) {
                sb.append("  Conditions with lost notify() calls:\n");
                for (String entry : missedConditions) {
                    sb.append("    - ").append(entry).append("\n");
                    SiteCapture.Site site = waitedAt.get(entry);
                    if (site != null) {
                        sb.append("      ").append(SiteCapture.REPORT_LINE).append("waited ")
                                .append(site.render()).append('\n');
                    }
                }
            } else if (abandonedDrains.isEmpty() && reArmingDrains.isEmpty() && lostFlags.isEmpty()) {
                sb.append("  No missed signals detected.\n");
            }
            if (!lostFlags.isEmpty()) {
                sb.append("  Stop flags cleared before anyone saw them set:\n");
                for (String entry : lostFlags) {
                    sb.append("    - ").append(entry).append("\n");
                    SiteCapture.Site site = clearedAt.get(entry);
                    if (site != null) {
                        sb.append("      ").append(SiteCapture.REPORT_LINE).append("cleared ")
                                .append(site.render()).append('\n');
                    }
                }
                sb.append("""
  Why: A stop() that sets a flag before the loop it stops has started is undone when the loop clears the
     flag as it starts. Nothing read the flag in between, so the stop is lost, and the loop runs on (or a
     latch the stop should release never is).
  Fix:
    - Do not reset the stop flag on the loop's start path; set it false once, at construction
    - Or make start and stop one state machine: compareAndSet(NEW, RUNNING) to start, and have stop() move
      any state to STOPPED, so a start that finds STOPPED does not run
""");
            }
            if (!abandonedDrains.isEmpty()) {
                sb.append("  Drains that returned with work still counted:\n");
                for (String entry : abandonedDrains) {
                    sb.append("    - ").append(entry).append("\n");
                    SiteCapture.Site site = scheduledAt.get(entry);
                    if (site != null) {
                        sb.append("      ").append(SiteCapture.REPORT_LINE).append("scheduled ")
                                .append(site.render()).append('\n');
                    }
                }
                sb.append("""
  Why: A work-in-progress counter lets only the add that finds it at 0 schedule the drain; every other
     add counts its work and trusts the running drain to come back for it. A drain that returns with the
     counter above 0 and does not schedule itself again leaves that work counted and unscheduled, and
     every later add finds the counter above 0 too, so none of them schedules the drain again.
  Fix:
    - Loop until the counter reaches 0 before returning (missed = wip.addAndGet(-missed) while missed != 0),
      or schedule the drain again before returning with work still counted
    - When the drain stops for a window or backpressure, have the event that reopens it (an ack, the channel
      becoming writable) schedule the drain whenever the counter is above 0
""");
            }
            if (!reArmingDrains.isEmpty()) {
                sb.append("  Drains that kept re-arming without taking:\n");
                for (String entry : reArmingDrains) {
                    sb.append("    - ").append(entry).append("\n");
                    SiteCapture.Site site = scheduledAt.get(entry);
                    if (site != null) {
                        sb.append("      ").append(SiteCapture.REPORT_LINE).append("scheduled ")
                                .append(site.render()).append('\n');
                    }
                }
                sb.append("""
  Why: The drain keeps scheduling a task of its own class with a delay and takes nothing, while work stays
     counted. That is either a back-off: the drain waits for something other than this counter (a channel
     becoming writable, a window opening) and checks again; or a timer or heartbeat of the drain's class
     that keeps running beside a drain that returned and was never scheduled again. The calls alone do
     not tell the two apart.
  Fix:
    - If it is a back-off, nothing is lost as long as the event it waits for comes; make sure that event
      schedules the drain, or bound how long the drain backs off
    - If it is a timer beside a drain that returned, loop until the counter reaches 0 before returning,
      or schedule the drain again before returning with work still counted
""");
            }
            if (missedConditions.isEmpty()
                    && (!abandonedDrains.isEmpty() || !reArmingDrains.isEmpty() || !lostFlags.isEmpty())) {
                return sb.toString();
            }

            sb.append("""
  Why: A notify() that fires before wait() is called is silently lost, and a wait() entered afterwards
     with nothing recording that the signal already happened never wakes. This is the "missed signal"
     (or "lost wakeup") problem: a wait began after a notify nobody received, and no notify reached it.
     A predicate loop whose timed wait runs out by design records the same sequence.
  Fix:
    - Always guard wait() with a state predicate in a while loop:
        synchronized(lock) { while (!ready) { lock.wait(); } }
    - The while loop re-checks the condition after every wakeup, so a signal that arrives before wait()
      is handled correctly — the thread checks the condition, sees it is true, and skips wait() entirely
    - Use notifyAll() instead of notify() to avoid leaving other waiters stranded\
""");
            return sb.toString();
        }
    }
}
