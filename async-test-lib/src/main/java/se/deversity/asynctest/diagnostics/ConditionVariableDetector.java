package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import java.time.Instant;
import java.util.List;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;

/**
 * Detects {@link Condition} waits that no signal accounts for.
 *
 * <p><strong>Findings and notes (#666).</strong> With the agent attached, an await judged by
 * {@link MissedSignalDetector}'s rule is a finding (#1255), described below. Otherwise only one
 * thing is a finding: a thread the lock
 * shows parked on the condition at analysis while the predicate registered with
 * {@code registerCondition(lock, condition, ready, name)} already holds, with no thread queued to
 * re-acquire the lock. Everything else below is a note in the report and does not decide
 * {@link ConditionVariableReport#hasIssues()}: a thread parked on a condition registered with its
 * lock but no predicate (an idle consumer parks the same way), a recorded await with no recorded exit
 * on a condition registered without its lock, an await abandoned in an earlier round, and a missing
 * signal, which is decided only from the body's own {@code recordAwaitExit(..., false)} with no
 * {@code recordSignal}. Each is the body's declaration or the lock alone, and correct code produces
 * them too.
 *
 * <p><strong>The model.</strong> Every await is paired with the signals that could have woken it,
 * per condition and per thread:
 * <ul>
 *   <li>a {@code signal()} recorded while at least one waiter has no wakeup owed to it owes one
 *       wakeup; a {@code signalAll()} owes one to every such waiter;</li>
 *   <li>an await that exits as woken ({@code timedOut == false}) settles one owed wakeup. If
 *       none is owed, the await returned with no signal behind it and that is the
 *       <em>missing signal</em> note;</li>
 *   <li>an await that exits with {@code timedOut == true} is a waiter that stopped waiting. It is
 *       not a finding: a bounded poll that is never signalled by design runs exactly this way;</li>
 *   <li>a thread still inside an await when the run is analysed is a <em>stuck waiter</em>;</li>
 *   <li>an exit recorded on a thread that has no open await is ignored, so the waiter count can
 *       never go negative.</li>
 * </ul>
 * Notes are therefore per wait, not per run: one signal anywhere does not silence a second
 * waiter that nothing woke (#583).
 *
 * <p><strong>Stuck waiters, read from the lock.</strong> Register a condition together with the
 * lock that created it, {@link #registerCondition(ReentrantLock, Condition, String)} or
 * {@link #registerCondition(ReentrantReadWriteLock, Condition, String)}, and a stuck waiter is
 * what the lock reports: at analysis the detector takes the lock with {@code tryLock()} and reads
 * {@code getWaitQueueLength(condition)}, so a thread parked on the condition is reported whether
 * or not its await was recorded, and a recorded await with no thread parked behind it (the body
 * recorded it and then threw, or found its predicate true and never called {@code await()}) is a
 * note, not a finding (#592). A lock held by another thread at analysis, or a lock that did not
 * create the condition, cannot be read; nothing is reported from it and the report says so. With
 * no predicate registered, a thread the lock shows parked is a note (#666), because an idle
 * consumer parks exactly the same way. With a condition registered without its lock, a recorded
 * await with no recorded exit is a note too.
 *
 * <p>The lock is read once the round's workers have quiesced. The runner interrupts a worker that
 * outlives the round timeout before analysis, and an interrupted await leaves the condition's
 * queue, so a worker parked on the condition until the timeout is not in the lock's count: its
 * round fails with the timeout instead. A waiter the body started on a thread of its own, still
 * parked when the run ends, is.
 *
 * <p><strong>Rounds.</strong> A platform worker is reused by the next invocation round, and a
 * thread cannot be inside two awaits at once. An await a thread recorded in an earlier round and
 * never exited, followed by an await from the same thread in a later round, is an abandoned wait:
 * it is noted as an abandoned wait from that earlier round, and the new await starts with no
 * wakeup owed to it (#593). A second await from the same
 * thread within one round is the same wait continuing (a {@code while} loop that records its exit
 * once, after the loop), and a waiter that stays parked across a round boundary is not abandoned
 * by the boundary alone.
 *
 * <p><strong>What is not a finding.</strong> A signal made while nobody waits is how correct
 * code runs whenever the producer gets there first: the consumer tests its predicate before it
 * awaits and never waits at all. The count is shown in the report as a note and does not decide
 * {@link ConditionVariableReport#hasIssues()}. Telling a stuck waiter from an idle consumer needs
 * the predicate, which the {@code registerCondition(lock, condition, ready, name)} overloads pass
 * in (#643): a thread parked while {@code ready} is false is an idle consumer and only a note.
 * Neither is a thread parked while {@code ready} holds and other threads are queued to acquire the
 * lock: a signalled waiter sits in that queue until it re-acquires, and a {@code tryLock()} that
 * barges in first sees the waiters it did not wake still parked (#657). That is a note, which
 * unrelated contention on the lock at analysis can also produce.
 *
 * <p><strong>Recording contract.</strong> Record a signal while holding the condition's lock,
 * before or right after calling {@code signal()}, so no waiter can record its exit first. Record
 * an exit only for the thread that recorded the await, with {@code timedOut} set from the timed
 * await's return value ({@code !condition.await(t, unit)}, or {@code awaitNanos(...) <= 0}).
 * A spurious wakeup recorded as woken reads as a missing signal; the JDK permits them, so
 * record the exit only once the loop's predicate check is done. That is one reason the missing
 * signal is a note.
 *
 * <p><strong>Or attach the agent (#1255).</strong> With {@code collections=true} the agent weaves
 * {@code Condition.await} in all five forms, {@code signal} and {@code signalAll}, and marks every
 * backward jump that encloses a woven await, as it does for {@code Object.wait}. Those awaits and
 * signals are judged by the rule {@link MissedSignalDetector} applies to a woven monitor: an await
 * that began after a signal no thread was waiting for, received no signal of its own, and whose
 * thread reached no back-edge after waking in the same round is a lost signal. The back-edge is the
 * guarded-loop excuse, so {@code while (!ready) await(...)} that runs out after a lost signal stays
 * silent. That finding is graded {@link TrustTier#PROMPT}, as {@code MISSED_SIGNAL} is, because the
 * same limits apply: a loop in one method around a bare {@code await()} in another reads as an
 * {@code if}. A stuck waiter, read from the lock, stays {@link TrustTier#VERDICT}. This path is
 * kept apart from the recorded one, which it neither reads nor feeds.
 *
 * <p>Usage:
 * <pre>{@code
 * @AsyncTest(threads = 4, includes = DetectorType.CONDITION_VARIABLES)
 * void consumerAndProducer() throws InterruptedException {
 *     var monitor = AsyncTestContext.conditionVariableDetector();
 *     // lock: the ReentrantLock that made it; the predicate is what the waiter waits for
 *     monitor.registerCondition(lock, ready, () -> dataReady, "data-ready");
 *
 *     lock.lock();
 *     try {
 *         while (!dataReady) {                       // consumer
 *             monitor.recordAwait(ready, "data-ready");
 *             boolean signalled = ready.await(50, TimeUnit.MILLISECONDS);
 *             monitor.recordAwaitExit(ready, "data-ready", !signalled);
 *             if (!signalled) {
 *                 return;                            // gave up: not a finding
 *             }
 *         }
 *     } finally {
 *         lock.unlock();
 *     }
 * }
 *
 * // Producer, elsewhere, under the same lock:
 * //   dataReady = true;
 * //   monitor.recordSignal(ready, "data-ready", true);
 * //   ready.signalAll();
 * }</pre>
 */
public class ConditionVariableDetector extends AbstractInstanceDetector<ConditionVariableDetector.ConditionState> implements RoundScoped {

    /** {@code waitQueue} result: the lock was held by another thread, so it was not read. */
    private static final int LOCK_HELD = -1;
    /** {@code waitQueue} result: the registered lock did not create the condition. */
    private static final int NOT_OWNED = -2;

    /** Query result for a condition's wait queue and its waiter predicate. */
    static final class WaitQueueResult {
        final int parked;
        final boolean hasPredicate;
        final boolean predicateSatisfied;
        /** What the predicate threw when evaluated, or {@code null} when it returned. */
        final @Nullable String predicateFailure;
        /**
         * The predicate held and other threads were queued to acquire the lock at the same moment:
         * one of them may be a signalled waiter about to re-acquire and consume (#657).
         */
        final boolean lockQueued;

        WaitQueueResult(int parked, boolean hasPredicate, boolean predicateSatisfied) {
            this(parked, hasPredicate, predicateSatisfied, null, false);
        }

        WaitQueueResult(int parked, boolean hasPredicate, boolean predicateSatisfied,
                        @Nullable String predicateFailure, boolean lockQueued) {
            this.parked = parked;
            this.hasPredicate = hasPredicate;
            this.predicateSatisfied = predicateSatisfied;
            this.predicateFailure = predicateFailure;
            this.lockQueued = lockQueued;
        }
    }

    @FunctionalInterface
    interface WaitQueueQuery {
        WaitQueueResult query();
    }

    /** Everything recorded about one condition; every field is guarded by the state's monitor. */
    static final class ConditionState {
        final String name;
        /**
         * Threads currently inside a recorded await on this condition, each with the invocation
         * epoch its await began in.
         */
        final Map<Long, Long> openAwaits = new HashMap<>();
        /** Wakeups owed by signals to current waiters and not yet settled by an exit. */
        int owedWakeups;
        int awaitCount;
        int signalCount;
        int signalAllCount;
        int signalsWithNoWaiter;
        int timedOutAwaits;
        int unsignalledWakeups;
        /** Awaits from an earlier round that the same thread replaced with a new one (#593). */
        int abandonedAwaits;
        final Set<Long> signallingThreads = new HashSet<>();
        long lastSignalNanos;
        boolean signalled;
        /**
         * Reads the owning lock's wait queue length for this condition, or {@link #LOCK_HELD} /
         * {@link #NOT_OWNED}; {@code null} when the condition was registered without its lock.
         */
        @Nullable WaitQueueQuery waitQueue;
        boolean hasPredicate;

        ConditionState(String name) {
            this.name = name;
        }
    }

    @Override
    ConditionState newState(Object instance, String label) {
        return new ConditionState(label);
    }

    /** Bumped at the start of every invocation round; read on the recording threads. */
    private final AtomicLong invocationEpoch = new AtomicLong();
    private volatile boolean enabled = true;
    /** The woven path (#1255): awaits and signals the agent saw, under the monitor rule. */
    private final MissedSignalDetector observed = new MissedSignalDetector("await", "signal");

    /**
     * Register a Condition for monitoring. A recorded await with no recorded exit on a condition
     * registered this way is a note, not a finding (#666); register the owning lock and the
     * waiter's predicate with {@link #registerCondition(ReentrantLock, Condition, BooleanSupplier,
     * String)} to have a stuck waiter decided.
     *
     * @param condition the Condition to monitor
     * @param name a descriptive name for reporting
     */
    public void registerCondition(Condition condition, String name) {
        // First registration wins: re-registering a subject must not discard what has
        // been observed about it. An @AsyncTest body runs once per thread, so a consumer
        // registering inside it registers once per worker.
        stateFor(condition, name);
    }

    /**
     * Register a Condition together with the {@link ReentrantLock} that created it, so the waiters
     * are read from the lock's wait queue at analysis rather than from the recorded awaits. With no
     * predicate a thread parked there is a note, not a finding (#666): an idle consumer parks the
     * same way. Registering the lock after a plain {@link #registerCondition(Condition, String)}
     * keeps what was already recorded.
     *
     * @param lock the lock whose {@code newCondition()} made {@code condition}; {@code null}
     *             registers the condition without a lock
     * @param condition the Condition to monitor
     * @param name a descriptive name for reporting
     * @since 1.12.1
     */
    public void registerCondition(@Nullable ReentrantLock lock, Condition condition, String name) {
        registerCondition(lock, condition, null, name);
    }

    /**
     * Register a Condition made by a {@link ReentrantReadWriteLock}'s write lock, so the waiters are
     * read from the lock's wait queue at analysis rather than from the recorded awaits. With no
     * predicate a thread parked there is a note, not a finding (#666).
     *
     * @param lock the read-write lock whose {@code writeLock().newCondition()} made
     *             {@code condition}; {@code null} registers the condition without a lock
     * @param condition the Condition to monitor
     * @param name a descriptive name for reporting
     * @since 1.12.1
     */
    public void registerCondition(@Nullable ReentrantReadWriteLock lock, Condition condition, String name) {
        registerCondition(lock, condition, null, name);
    }

    /**
     * Register a Condition together with the {@link ReentrantLock} that created it and the waiter's
     * state predicate ({@code ready}), so a stuck waiter is confirmed only when the lock shows a thread
     * parked on the condition at analysis <em>while</em> {@code ready.getAsBoolean()} already holds.
     *
     * <p>A thread parked on the condition while {@code ready} is false is an idle consumer waiting
     * for work and is noted in the report as context without failing the run (#643).
     *
     * <p>A thread parked while {@code ready} holds is not confirmed stuck either when other threads
     * are queued to acquire the lock at analysis ({@code lock.hasQueuedThreads()}): a waiter that
     * {@code signal()} woke is in that queue until it re-acquires the lock and consumes, and the
     * waiters it did not wake stay parked meanwhile. It is a note, not a finding (#657). The same
     * note appears when the queued threads are unrelated contention, so a real stuck waiter behind a
     * contended lock is noted rather than reported.
     *
     * @param lock the lock whose {@code newCondition()} made {@code condition}; {@code null}
     *             registers the condition without a lock
     * @param condition the Condition to monitor
     * @param ready supplier evaluated under the lock at analysis; returns {@code true} when the
     *              condition the waiter waits for is already satisfied. A supplier that throws
     *              leaves the parked threads unconfirmed, with the exception in the report. It is
     *              not evaluated when {@code lock} is {@code null}, since the lock is what shows
     *              a thread parked
     * @param name a descriptive name for reporting
     * @since 1.12.1
     */
    public void registerCondition(@Nullable ReentrantLock lock, Condition condition,
                                  @Nullable BooleanSupplier ready, String name) {
        ConditionState state = stateFor(condition, name);
        if (state != null && lock != null) {
            attachWaitQueue(state, waitQueueOf(lock, condition, ready), ready != null);
        }
    }

    /**
     * Register a Condition made by a {@link ReentrantReadWriteLock}'s write lock together with the
     * waiter's state predicate ({@code ready}), so a stuck waiter is confirmed only when the lock
     * shows a thread parked on the condition at analysis while {@code ready.getAsBoolean()} already holds.
     *
     * <p>A thread parked on the condition while {@code ready} is false is an idle consumer waiting
     * for work and is noted in the report as context without failing the run (#643).
     *
     * <p>A thread parked while {@code ready} holds is not confirmed stuck either when other threads
     * are queued to acquire the lock at analysis ({@code lock.hasQueuedThreads()}): a waiter that
     * {@code signal()} woke is queued for the write lock until it re-acquires it and consumes, and
     * the waiters it did not wake stay parked meanwhile. It is a note, not a finding (#657). The
     * query counts queued readers too, which cannot consume, so a real stuck waiter behind readers
     * or other contention is noted rather than reported.
     *
     * @param lock the read-write lock whose {@code writeLock().newCondition()} made
     *             {@code condition}; {@code null} registers the condition without a lock
     * @param condition the Condition to monitor
     * @param ready supplier evaluated under the lock at analysis; returns {@code true} when the
     *              condition the waiter waits for is already satisfied. A supplier that throws
     *              leaves the parked threads unconfirmed, with the exception in the report. It is
     *              not evaluated when {@code lock} is {@code null}, since the lock is what shows
     *              a thread parked
     * @param name a descriptive name for reporting
     * @since 1.12.1
     */
    public void registerCondition(@Nullable ReentrantReadWriteLock lock, Condition condition,
                                  @Nullable BooleanSupplier ready, String name) {
        ConditionState state = stateFor(condition, name);
        if (state != null && lock != null) {
            attachWaitQueue(state, waitQueueOf(lock, condition, ready), ready != null);
        }
    }

    /** Reads {@code lock}'s wait queue for {@code condition} and evaluates {@code ready} without blocking. */
    private static WaitQueueQuery waitQueueOf(ReentrantLock lock, Condition condition,
                                              @Nullable BooleanSupplier ready) {
        return () -> {
            if (!lock.tryLock()) {
                return new WaitQueueResult(LOCK_HELD, ready != null, false);
            }
            try {
                int parked = lock.getWaitQueueLength(condition);
                boolean satisfied = false;
                String failure = null;
                if (parked > 0 && ready != null) {
                    try {
                        satisfied = ready.getAsBoolean();
                    } catch (RuntimeException | Error thrown) {
                        // Neither satisfied nor idle: reported as unconfirmed, never silently idle.
                        failure = thrown.toString();
                    }
                }
                // Read under the lock, with the predicate: a signalled waiter sits in this queue until
                // it re-acquires, so tryLock() barging in first sees the rest still parked (#657).
                boolean queued = satisfied && lock.hasQueuedThreads();
                return new WaitQueueResult(parked, ready != null, ready == null || satisfied, failure, queued);
            } catch (IllegalArgumentException notThisLocksCondition) {
                return new WaitQueueResult(NOT_OWNED, ready != null, false);
            } finally {
                lock.unlock();
            }
        };
    }

    /** Reads the write lock's wait queue for {@code condition} and evaluates {@code ready} without blocking. */
    private static WaitQueueQuery waitQueueOf(ReentrantReadWriteLock lock, Condition condition,
                                              @Nullable BooleanSupplier ready) {
        return () -> {
            if (!lock.writeLock().tryLock()) {
                return new WaitQueueResult(LOCK_HELD, ready != null, false);
            }
            try {
                int parked = lock.getWaitQueueLength(condition);
                boolean satisfied = false;
                String failure = null;
                if (parked > 0 && ready != null) {
                    try {
                        satisfied = ready.getAsBoolean();
                    } catch (RuntimeException | Error thrown) {
                        // Neither satisfied nor idle: reported as unconfirmed, never silently idle.
                        failure = thrown.toString();
                    }
                }
                // Readers and writers alike: the public API cannot tell them apart. A queued reader
                // cannot consume, so it only ever turns a finding into a note, never the reverse (#657).
                boolean queued = satisfied && lock.hasQueuedThreads();
                return new WaitQueueResult(parked, ready != null, ready == null || satisfied, failure, queued);
            } catch (IllegalArgumentException notThisLocksCondition) {
                return new WaitQueueResult(NOT_OWNED, ready != null, false);
            } finally {
                lock.writeLock().unlock();
            }
        };
    }

    private @Nullable ConditionState stateFor(@Nullable Condition condition, @Nullable String name) {
        if (!enabled || condition == null) {
            return null;
        }
        // Registers once; a putIfAbsent of a fresh state built one on every call.
        return stateFor(condition, name, "condition");
    }

    private static void attachWaitQueue(ConditionState state, WaitQueueQuery waitQueue, boolean hasPredicate) {
        synchronized (state) {
            if (state.waitQueue == null || (!state.hasPredicate && hasPredicate)) {
                state.waitQueue = waitQueue;
                state.hasPredicate = hasPredicate;
            }
        }
    }

    /**
     * Internal: called at the start of each invocation round, so an await a pooled worker left
     * open in an earlier round is not merged into its await in this one (#593). Open awaits are
     * kept: a waiter may legitimately stay parked across the boundary.
     *
     * @since 1.12.1
     */
    @Override
    public void markInvocationStart() {
        invocationEpoch.incrementAndGet();
        observed.markInvocationStart();
    }

    /**
     * Internal: the agent saw the calling thread about to await {@code condition}, holding its
     * lock (#1255).
     *
     * @param condition the woven call's receiver, which keys the lost-signal tally; null is ignored
     * @return whether the await was taken, so its exit is to be recorded
     * @since 1.14.3
     */
    public boolean recordObservedAwait(Condition condition) {
        return recordObservedAwait(condition, false);
    }

    /**
     * Internal: {@link #recordObservedAwait(Condition)} for a caller that may be a thread the run
     * handed work to and not one of its workers (#1339); judged as
     * {@link MissedSignalDetector#recordObservedWait(Object, boolean)} judges such a thread's wait.
     *
     * @param condition the woven call's receiver; null is ignored
     * @param helper    whether the calling thread is not a worker of the run
     * @return whether the await was taken, so its exit is to be recorded
     * @since 1.14.3
     */
    public boolean recordObservedAwait(Condition condition, boolean helper) {
        return enabled && condition != null && observed.recordObservedWait(condition, helper);
    }

    /**
     * Internal: the agent saw the calling thread leave an await {@link #recordObservedAwait} took,
     * however it ended.
     *
     * @param condition the receiver its {@link #recordObservedAwait} was given
     * @since 1.14.3
     */
    public void recordObservedAwaitExit(Condition condition) {
        observed.recordObservedWakeup(condition);
    }

    /**
     * Internal: the agent saw the calling thread's await, one {@link #recordObservedAwait} took,
     * end in {@code InterruptedException}: cancelled, not woken, so it is not judged (#1501).
     *
     * @param condition the receiver its {@link #recordObservedAwait} was given
     * @since 1.15.0
     */
    public void recordObservedAwaitInterrupted(Condition condition) {
        observed.recordObservedWaitInterrupted(condition);
    }

    /**
     * Internal: the caller of the calling thread's timed await on {@code condition}, which timed
     * out, branched on that at once, {@code if (!ready.await(..)) return;} in a predicate loop: the
     * caller ended its loop itself, so the await is confirmed as a loop's (#1501).
     *
     * @param condition the timed await's receiver
     * @since 1.15.0
     */
    public void recordObservedAwaitTimeoutHandled(Condition condition) {
        if (enabled) {
            observed.recordObservedTimeoutHandled(condition);
        }
    }

    /**
     * Internal: the agent saw the calling thread about to signal {@code condition}, holding its
     * lock.
     *
     * @param condition the woven call's receiver, matched against the awaits on the same object;
     *                  null is ignored
     * @since 1.14.3
     */
    public void recordObservedSignal(Condition condition) {
        if (enabled && condition != null) {
            observed.recordObservedNotify(condition);
        }
    }

    /**
     * Internal: the calling thread reached a backward jump enclosing a woven await (#1255).
     *
     * @since 1.14.3
     */
    public void recordObservedLoopBackEdge() {
        observed.recordObservedLoopBackEdge();
    }

    /**
     * Record an await() call, made by the thread that is about to wait.
     *
     * @param condition the condition being awaited, tracked by identity
     * @param name the condition name (should match registration)
     */
    public void recordAwait(Condition condition, String name) {
        if (!enabled || condition == null) {
            return;
        }
        ConditionState state = trackedState(condition);
        if (state == null) {
            return;
        }
        long thread = Thread.currentThread().threadId();
        long epoch = invocationEpoch.get();
        synchronized (state) {
            Long openedIn = state.openAwaits.put(thread, epoch);
            if (openedIn == null) {
                state.awaitCount++;
            } else if (openedIn.longValue() != epoch) {
                // A thread cannot be inside two awaits. Its open one began in an earlier round
                // whose body ended without recording the exit: that wait was abandoned, and this
                // await starts with no wakeup owed to it (#593).
                state.abandonedAwaits++;
                state.awaitCount++;
                state.owedWakeups = Math.min(state.owedWakeups, state.openAwaits.size() - 1);
            }
            // Same round: a loop awaiting again before its one recorded exit, the same wait.
        }
    }

    /**
     * Record an await() exit, made by the thread that recorded the await.
     *
     * @param condition the condition that was awaited, tracked by identity
     * @param name the condition name (should match registration)
     * @param timedOut true if the await gave up because its time ran out, false if it returned
     *                 as woken
     */
    public void recordAwaitExit(Condition condition, String name, boolean timedOut) {
        if (!enabled || condition == null) {
            return;
        }
        ConditionState state = trackedState(condition);
        if (state == null) {
            return;
        }
        long thread = Thread.currentThread().threadId();
        synchronized (state) {
            if (state.openAwaits.remove(thread) == null) {
                return; // no open await on this thread: nothing to pair
            }
            if (timedOut) {
                state.timedOutAwaits++;
            } else if (state.owedWakeups > 0) {
                state.owedWakeups--;
            } else {
                state.unsignalledWakeups++;
            }
            // A signal can only be owed to a waiter that is still waiting. A timed-out waiter
            // may have been the one a signal() counted; the JDK hands that signal on to the
            // next waiter, so keep the debt but never more of it than there are waiters.
            state.owedWakeups = Math.min(state.owedWakeups, state.openAwaits.size());
        }
    }

    /**
     * Record a signal() or signalAll() call, made while holding the condition's lock.
     *
     * @param condition the condition being signalled, tracked by identity
     * @param name the condition name (should match registration)
     * @param isSignalAll true if signalAll(), false if signal()
     */
    public void recordSignal(Condition condition, String name, boolean isSignalAll) {
        if (!enabled || condition == null) {
            return;
        }
        ConditionState state = trackedState(condition);
        if (state == null) {
            return;
        }
        long thread = Thread.currentThread().threadId();
        synchronized (state) {
            if (isSignalAll) {
                state.signalAllCount++;
            } else {
                state.signalCount++;
            }
            state.signallingThreads.add(thread);
            state.lastSignalNanos = System.nanoTime();
            state.signalled = true;

            int unwoken = state.openAwaits.size() - state.owedWakeups;
            if (unwoken <= 0) {
                state.signalsWithNoWaiter++;
            } else {
                state.owedWakeups += isSignalAll ? unwoken : 1;
            }
        }
    }

    /**
     * Analyze Condition usage for issues.
     *
     * @return a report of detected issues
     */
    public ConditionVariableReport analyze() {
        ConditionVariableReport report = new ConditionVariableReport();
        report.enabled = enabled;
        report.lostSignals.addAll(observed.lostSignals(report.lostSignalSites));

        for (ConditionState state : states()) {
            synchronized (state) {
                analyze(state, report);
            }
        }

        report.fillStructuredViolations();
        return DetectorFailurePolicy.checkedReport(this, report);
    }

    private static void analyze(ConditionState state, ConditionVariableReport report) {
        if (state.unsignalledWakeups > 0) {
            report.unsignalledWakeups.add(String.format(
                "%s: %d await(s) returned as woken with no signal()/signalAll() recorded while "
                    + "they waited (%d signal(s) recorded in total, %d with nobody waiting)",
                state.name, state.unsignalledWakeups,
                state.signalCount + state.signalAllCount, state.signalsWithNoWaiter));
        }

        String lastSignal = state.signalled
            ? "last signal " + (System.nanoTime() - state.lastSignalNanos) / 1_000_000 + "ms ago"
            : "never signalled";
        int recordedOpen = state.openAwaits.size();
        WaitQueueQuery waitQueue = state.waitQueue;
        if (waitQueue == null) {
            if (recordedOpen > 0) {
                report.askCaller(String.format(
                    "%s: %d thread(s) still waiting at analysis by their recorded awaits, but the "
                        + "condition was registered without its lock, so nothing confirms they are "
                        + "parked or that what they wait for arrived; register it with "
                        + "registerCondition(lock, condition, ready, name) (%s)",
                    state.name, recordedOpen, lastSignal));
            }
            if (state.abandonedAwaits > 0) {
                report.unconfirmedWaits.add(String.format(
                    "%s: %d await(s) recorded in an earlier round never exited: the same thread "
                        + "awaited again in a later round, so that round's body ended inside the wait",
                    state.name, state.abandonedAwaits));
            }
        } else {
            // tryLock() inside: never blocks, so holding the state's monitor here cannot deadlock
            // against a recording thread that holds the lock and waits for the monitor.
            WaitQueueResult result = waitQueue.query();
            int parked = result.parked;
            if (parked > 0) {
                if (result.hasPredicate) {
                    if (result.predicateFailure != null) {
                        report.askCaller(String.format(
                            "%s: %d thread(s) parked on the condition at analysis, but its predicate threw "
                                + "%s, so they are neither confirmed stuck nor idle (%s)",
                            state.name, parked, result.predicateFailure, lastSignal));
                    } else if (result.predicateSatisfied && result.lockQueued) {
                        report.unconfirmedWaits.add(String.format(
                            "%s: %d thread(s) parked on the condition at analysis while its predicate is "
                                + "satisfied, but other threads were queued to acquire the lock: a signalled "
                                + "waiter may be about to re-acquire it and consume, so they are not confirmed "
                                + "stuck (the queued threads may instead be unrelated contention, which would "
                                + "hide a real stuck waiter here; %s)",
                            state.name, parked, lastSignal));
                    } else if (result.predicateSatisfied) {
                        report.stuckWaiters.add(String.format(
                            "%s: %d thread(s) parked in await() at analysis while its predicate is satisfied, "
                                + "read from the lock (%s; %d recorded await(s) still open)",
                            state.name, parked, lastSignal, recordedOpen));
                    } else {
                        report.unconfirmedWaits.add(String.format(
                            "%s: %d thread(s) parked on the condition at analysis, but its predicate is false "
                                + "(idle consumer; %s)",
                            state.name, parked, lastSignal));
                    }
                } else {
                    report.askCaller(String.format(
                        "%s: %d thread(s) parked in await() at analysis, read from the lock, but no predicate "
                            + "was registered, so an idle consumer cannot be told from a stuck waiter; "
                            + "register it with registerCondition(lock, condition, ready, name) (%s; %d "
                            + "recorded await(s) still open)", state.name, parked, lastSignal, recordedOpen));
                }
            } else if (parked == LOCK_HELD) {
                report.unconfirmedWaits.add(String.format(
                    "%s: the lock was held by another thread at analysis, so its waiters could not "
                        + "be read; %d recorded await(s) still open are not reported",
                    state.name, recordedOpen + state.abandonedAwaits));
            } else if (parked == NOT_OWNED) {
                report.askCaller(String.format(
                    "%s: the registered lock does not own this condition, so its waiters could not "
                        + "be read; register the lock whose newCondition() made it", state.name));
            }
            int unconfirmed = Math.max(0, recordedOpen - Math.max(parked, 0)) + state.abandonedAwaits;
            if (parked >= 0 && unconfirmed > 0) {
                report.unconfirmedWaits.add(String.format(
                    "%s: %d recorded await(s) never exited, but the lock does not show them parked "
                        + "on the condition: the waiter left without recording its exit (it threw, was "
                        + "interrupted, or never called await())", state.name, unconfirmed));
            }
        }

        if (state.signalsWithNoWaiter > 0) {
            report.signalsWithNoWaiter.add(String.format(
                "%s: %d signal(s) made with nobody waiting",
                state.name, state.signalsWithNoWaiter));
        }

        if (state.awaitCount > 0 || !state.signallingThreads.isEmpty()) {
            report.threadActivity.add(String.format(
                "%s: %d awaits (%d timed out, %d abandoned in an earlier round), "
                    + "%d signalling threads, %d signals, %d signalAll",
                state.name, state.awaitCount, state.timedOutAwaits, state.abandonedAwaits,
                state.signallingThreads.size(),
                state.signalCount,
                state.signalAllCount));
        }
    }

    /**
     * Report class for Condition variable analysis.
     */
    public static class ConditionVariableReport implements GradedFindings {
        private boolean enabled = true;
        /** Findings from the woven path: awaits judged by the monitor rule (#1255). */
        final List<String> lostSignals = new ArrayList<>();
        /** Where the first await of each lost-signal finding was made (#1727). */
        final Map<String, SiteCapture.Site> lostSignalSites = new HashMap<>();
        /** The findings: threads parked while their registered predicate holds (#643, #666). */
        final List<String> stuckWaiters = new ArrayList<>();
        /**
         * Notes, not findings: awaits that returned as woken with no recorded signal behind them,
         * decided from the body's own records alone (#666).
         */
        final List<String> unsignalledWakeups = new ArrayList<>();
        /** Notes, not findings: a signal with nobody waiting is normal predicate-guarded code. */
        final List<String> signalsWithNoWaiter = new ArrayList<>();
        /**
         * Notes, not findings: waiters nothing confirms are stuck. Recorded awaits the registered
         * lock does not show parked, locks that could not be read (#592), threads parked with no
         * predicate registered, recorded awaits on a condition registered without its lock, and
         * awaits abandoned in an earlier round (#666).
         */
        final List<String> unconfirmedWaits = new ArrayList<>();
        /**
         * The unconfirmed waits that only the caller can settle, by registering the condition's own
         * lock or a predicate that does not throw (#816); each is also in {@link #unconfirmedWaits}.
         */
        private final List<String> callerNotes = new ArrayList<>();
        /**
         * One line per condition object, named but not keyed by the name: two conditions may
         * share a name, and filed under it the second one's line overwrote the first's (#789).
         */
        final List<String> threadActivity = new ArrayList<>();

        /**
         * Check if any issues were detected.
         *
         * @return {@code true} when the registered lock showed a thread parked on the condition at
         *         analysis while the registered predicate held (#666); every other observation is
         *         a note
         */
        public boolean hasIssues() {
            return !stuckWaiters.isEmpty() || !lostSignals.isEmpty();
        }

        /**
         * {@return a grade per finding} A stuck waiter is read from the lock, a verdict; a lost
         * signal is inferred from the woven sequence, as {@code MISSED_SIGNAL} infers it (#1255).
         */
        @Override
        public List<GradedFindings.Grade> grades() {
            List<GradedFindings.Grade> out = new ArrayList<>();
            for (String lost : lostSignals) {
                out.add(new GradedFindings.Grade(IssueSeverity.HIGH, TrustTier.PROMPT, lost,
                        DetectorTrust.Evidence.OBSERVED));
            }
            for (String waiter : stuckWaiters) {
                out.add(new GradedFindings.Grade(IssueSeverity.HIGH, TrustTier.VERDICT, waiter,
                        DetectorTrust.Evidence.OBSERVED));
            }
            return out;
        }

        /** Adds an unconfirmed wait the caller can settle by changing how the condition is registered. */
        void askCaller(String note) {
            unconfirmedWaits.add(note);
            callerNotes.add(note);
        }

        /**
         * {@return the notes that ask the caller to change a registration, each naming the change:
         * waits on a condition registered without its lock, parked threads with no predicate
         * registered or a predicate that threw, and a registered lock that did not make the condition}
         *
         * <p>These are the notes that stop this detector from deciding anything about a condition, so
         * the runner logs them when {@link #hasIssues()} is {@code false}, since the report itself is
         * printed only when it has a finding (#816). The other notes (an idle consumer, a signal with
         * nobody waiting, a wakeup with no recorded signal, a lock held or contended at analysis, an
         * await abandoned or left unrecorded) are what correct code produces too, and stay in the
         * report text.
         *
         * @since 1.12.3
         */
        public List<String> notes() {
            return List.copyOf(callerNotes);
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
            IssueSeverity severity = IssueSeverity.markedIn(toString()).orElse(IssueSeverity.HIGH);
            for (String lost : lostSignals) {
                SiteCapture.Site site = lostSignalSites.get(lost);
                structuredViolations.add(new Violation("ConditionVariables", severity,
                        lost, site == null ? List.of() : List.of(site), Map.of(), Instant.now()));
            }
            for (String waiter : stuckWaiters) {
                structuredViolations.add(new Violation("ConditionVariables", severity,
                        waiter, List.of(), Map.of(), Instant.now()));
            }
        }

        @Override
        public String toString() {
            if (!enabled) {
                return "ConditionVariableReport: disabled";
            }

            StringBuilder sb = new StringBuilder();
            sb.append("CONDITION VARIABLE ISSUES DETECTED:\n");

            if (!lostSignals.isEmpty()) {
                sb.append("  Lost Signals (an await the agent saw begin after a signal nobody was "
                        + "waiting for, with no loop re-testing the state):\n");
                for (String issue : lostSignals) {
                    sb.append("    - ").append(issue).append("\n");
                    SiteCapture.Site site = lostSignalSites.get(issue);
                    if (site != null) {
                        sb.append("      ").append(SiteCapture.REPORT_LINE).append("waited ")
                                .append(site.render()).append('\n');
                    }
                }
            }

            if (!stuckWaiters.isEmpty()) {
                sb.append("  Stuck Waiters:\n");
                for (String issue : stuckWaiters) {
                    sb.append("    - ").append(issue).append("\n");
                }
            }

            if (!unconfirmedWaits.isEmpty()) {
                sb.append("  Note, not a finding (only a thread the lock shows parked while its "
                        + "registered predicate holds is a stuck waiter):\n");
                for (String note : unconfirmedWaits) {
                    sb.append("    - ").append(note).append("\n");
                }
            }

            if (!unsignalledWakeups.isEmpty()) {
                sb.append("  Note, not a finding (an await recorded as woken with no recorded signal "
                        + "behind it: an unrecorded signal site, a spurious wakeup, or a lost signal):\n");
                for (String note : unsignalledWakeups) {
                    sb.append("    - ").append(note).append("\n");
                }
            }

            if (!signalsWithNoWaiter.isEmpty()) {
                sb.append("  Note, not a finding (signals with nobody waiting; correct when the "
                        + "consumer tests its predicate before it awaits):\n");
                for (String note : signalsWithNoWaiter) {
                    sb.append("    - ").append(note).append("\n");
                }
            }

            if (!threadActivity.isEmpty()) {
                sb.append("  Thread Activity:\n");
                for (String activity : threadActivity) {
                    sb.append("    - ").append(activity).append("\n");
                }
            }

            if (!hasIssues()) {
                sb.append("  No issues detected.\n");
            }

            sb.append("""
  Why: A thread still parked in await() at the end of the run is waiting for a signal nobody sent:
     the producer signalled a different condition, signalled before changing the state, or used
     signal() where two waiters needed waking. An await that returns as woken with no signal behind
     it means a signal site is not recorded, or a spurious wakeup was taken as a signal.
  Fix:
    - Always await() in a while loop: while (!ready) { condition.await(); }
    - Change the state, then signal the condition its waiters are parked on: ready = true; condition.signalAll();
    - Prefer signalAll() over signal() unless every waiter is interchangeable and exactly one should wake\
""");
            return sb.toString();
        }
    }
}
