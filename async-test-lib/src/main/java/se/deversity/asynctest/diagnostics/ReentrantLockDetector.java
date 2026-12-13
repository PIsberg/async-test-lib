package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Detects ReentrantLock misuse patterns.
 *
 * <p><strong>What it reports:</strong> a lock still held when the run is analysed by a thread that
 * is no longer working ({@link #analyze}), and a starvation the lock itself corroborated
 * ({@link #recordStarvation(ReentrantLock, String, long)}). Those are the two things
 * {@link ReentrantLockReport#hasIssues()} gates on.
 *
 * <p>The held lock is asked of the lock itself: {@link ReentrantLock#isLocked()} on every lock this
 * detector was told about, once the bodies have finished. A hold nobody gave back is what a
 * {@code lock()} without its {@code unlock()} leaves behind, whether the missing release is an
 * exception path with no {@code finally} or a helper that re-enters the lock and never releases
 * the extra hold; either way every later caller parks in {@code lock()} for good. Recorded acquire
 * and release counts cannot see the second shape, because the pair the caller instrumented is
 * balanced; the lock can. The analysing thread's own holds are never reported.
 *
 * <p>A hold is a leak only if its holder has stopped working (#609). The lock names its holder only
 * by name ({@code "Locked by thread X"}), and a name is not an identity: virtual threads are unnamed
 * by default, so every one of them is {@code ""}. So a hold is judged only when the name can be
 * nobody but the thread last recorded acquiring the lock while holding it
 * ({@link #recordLockAcquired}): the name is not empty, it is that thread's, and no other live
 * platform thread, nor any other live thread that recorded against the lock, carries it (#843,
 * #848, #855). The hold is then reported when that thread has finished
 * with the lock taken, or sits idle in a pool ({@code ThreadPoolExecutor.getTask},
 * {@code ForkJoinPool.awaitWork}), which is how a runner worker or an executor thread looks once the
 * task that took the lock has ended. A recorded holder that is alive and anywhere else may still
 * release the lock, so its hold is printed as context. So is every hold whose name identifies no
 * one: an unnamed virtual thread, a name another live thread shares, or a thread that
 * never recorded taking the lock, which, if it is virtual, no scan can list to see whether it is
 * still running. The runner names its workers, so a worker that records its acquisition and ends
 * holding the lock is reported. What remains is a virtual thread that never recorded against the
 * lock and carries the recorded thread's non-empty name.
 *
 * <p>With the agent attached the holder is identified by the lock itself: the agent opens
 * {@code java.util.concurrent.locks} to the library, which reads the owner {@code Thread} (#855). A
 * hold whose owner has terminated, or sits idle in a pool, is reported whatever the thread is
 * called, and one whose owner is still working is context; the name rules here and below apply
 * only where the owner cannot be read.
 *
 * <p>An unidentified hold is context rather than a finding of any grade (#855), although it misses
 * a real leak: a helper that re-enters the lock and keeps the extra hold on an unnamed virtual
 * thread, or on a thread that never recorded taking the lock, balances the recorded counts, so
 * {@link LockLeakDetector} has nothing to count either. A finding needs something correct code
 * cannot show, and here nothing is left. The runner guarantees only that its own workers have
 * finished when it analyses, and it names them; an unidentified holder is therefore a thread
 * outside that guarantee, one the body or the code under test started and nobody has joined, which
 * may legitimately still be working. For each shape the leak leaves exactly what correct code
 * leaves: an unnamed thread that recorded its pair inside a hold it later gave back where nothing
 * records, followed by another unnamed thread still working under the lock; or this run's worker,
 * which registered the lock and ended without taking it, while a same-named worker of another run
 * in parallel holds a shared lock. Even a {@code FACT} grade trips a {@code failOn} gate, and would
 * then fail correct code whenever such a holder happened to be inside its critical section at
 * analysis. Name the thread and record the acquisition, as the runner's workers do, and the hold
 * is judged; a hold by a named thread that never recorded taking the lock says so in
 * {@link ReentrantLockReport#notes()}, which the runner logs on a clean run (#816).
 *
 * <p><strong>What it records but does not report:</strong>
 * <ul>
 *   <li>{@code tryLock} timeouts ({@link #recordLockTimeout}). A timeout is how a timed acquire
 *       says the lock was busy, and a caller that backs off on the {@code false} return has done
 *       the right thing. Only a caller that discards the return and runs the critical section
 *       unguarded is wrong, and that is invisible to a record call made after the fact;
 *       {@code TRY_LOCK_MISUSE} observes the use of the return value and is the detector for it
 *       (#589). Timeouts are printed as context, and a timed-out lock is also checked for a held
 *       lock at analysis, which is often what the timeout was a symptom of.</li>
 *   <li>A recorded wait the lock did not corroborate ({@link #recordStarvation(String, long)}, or
 *       the lock overload with no barging seen). How long a thread waited is not evidence of
 *       starvation: a GC pause or a busy CI runner stretches every wait (#575), and a long queue
 *       behind a slow critical section is contention, not unfairness.</li>
 *   <li>Acquire and release counts. An unbalanced pair is as likely to mean the two halves were
 *       instrumented in different places as it is to mean a hold was leaked.
 *       {@link LockLeakDetector} is the detector for that question, and since issue #368 this one
 *       forwards its registrations and records there whenever both are enabled, so a caller who
 *       instruments only these methods still gets the imbalance reported rather than silence. See
 *       {@link #deferLeakReportingTo}. When the forwarded counts already show a leak on a lock,
 *       the held lock is left to that detector, so one leak is one finding.</li>
 * </ul>
 */
public class ReentrantLockDetector {

    /** Labels for objects the test gave no name, numbered per kind within this detector (#860). */
    private final UnnamedLabels unnamedLabels = new UnnamedLabels();

    private final Map<ReentrantLock, LockInfo> lockRegistry = new ConcurrentHashMap<>();
    /** Timeouts per lock. {@code ReentrantLock} keeps {@code Object}'s equality, so keys are identities. */
    private final Map<ReentrantLock, Integer> timeouts = new ConcurrentHashMap<>();
    /** What was seen on each lock at record time: who touched it, and who was passed over. */
    private final Map<ReentrantLock, Observed> observed = new ConcurrentHashMap<>();
    /** Starvations the lock corroborated: the finding. */
    private final Set<String> observedStarvation = ConcurrentHashMap.newKeySet();
    /** Recorded waits nothing corroborated: context. */
    private final Set<String> recordedWaits = ConcurrentHashMap.newKeySet();
    /** How many of those waits named no lock, so could never be judged: a note for the caller (#816). */
    private final AtomicInteger locklessWaits = new AtomicInteger();

    /**
     * Where to send acquire and release records, or {@code null} to keep them as context only.
     *
     * <p>{@link ReentrantLockReport#hasIssues()} gates on a lock held at analysis and on
     * corroborated starvation. The acquire and release counts are recorded and printed but never
     * trip it, which is right: this detector has no way to tell an unbalanced pair caused by a leak
     * from one caused by instrumentation that records the two halves in different places.
     * {@link LockLeakDetector} is the detector for that question.
     *
     * <p>What was wrong was the silence. The method names here invite a caller to record acquire
     * and release and expect a leak to be reported, and nothing said otherwise; a leaked hold went
     * unreported unless they had also instrumented a second detector's separate API. So the
     * registry hands this one the peer when both are enabled and every registration and record is
     * forwarded, which means the finding comes out under the name that owns it whichever API was
     * instrumented. See issue #368, and #361 for the same arrangement between the two read-write
     * lock detectors.
     */
    private volatile @Nullable LockLeakDetector leakReporter;

    /**
     * Sends acquire and release records to {@code peer}, which is the detector that reports leaks.
     *
     * <p>Called by {@code DetectorRegistry} when both detectors are enabled, as {@code
     * detectAll = true} and the default {@code Preset.ESSENTIALS} both do. With no peer set this detector's own behaviour is unchanged.
     *
     * @param peer the detector that will report lock leaks, or {@code null} to forward nothing
     */
    public void deferLeakReportingTo(@Nullable LockLeakDetector peer) {
        this.leakReporter = peer;
        if (peer != null) {
            lockRegistry.forEach((lock, info) -> peer.registerLock(lock, info.name));
        }
    }

    /**
     * The name each unregistered lock is printed under, numbered the first time one is needed.
     * {@code ReentrantLock} keeps {@code Object}'s equality, so keys are identities.
     */
    private final Map<ReentrantLock, String> unnamed = new ConcurrentHashMap<>();

    /**
     * {@return the registered name of {@code lock}, or a fallback kept for it} The fallback was
     * the identity hash, which two locks share often enough that their lines merged (#854).
     */
    private String nameOf(ReentrantLock lock) {
        LockInfo info = lockRegistry.get(lock);
        return info != null ? info.name
                : unnamed.computeIfAbsent(lock, l -> unnamedLabels.next("ReentrantLock"));
    }

    /** {@return what has been seen on {@code lock}, created on first use} */
    private Observed observedFor(ReentrantLock lock) {
        Observed seen = observed.get(lock);
        if (seen == null) {
            Observed fresh = new Observed();
            seen = observed.putIfAbsent(lock, fresh);
            if (seen == null) {
                seen = fresh;
            }
        }
        return seen;
    }

    /**
     * Register a ReentrantLock for monitoring.
     *
     * @param lock the lock being recorded, tracked by identity rather than equality
     * @param name a label identifying the lock in the report
     */
    public void registerLock(ReentrantLock lock, String name) {
        if (lock == null) return;
        LockLeakDetector peer = leakReporter;
        if (peer != null) {
            peer.registerLock(lock, name);
        }
        // First registration wins: re-registering a subject must not discard what has
        // been observed about it. An @AsyncTest body runs once per thread, so a consumer
        // registering inside it registers once per worker.
        lockRegistry.putIfAbsent(lock, new LockInfo(name));
        observedFor(lock).touch();
    }

    /**
     * Record a successful lock acquisition.
     *
     * <p>Call it while holding the lock, straight after acquiring. The lock is asked then which of
     * the threads that recorded against it are still queued, which is how a thread passed over by
     * another that barged ahead of it twice is seen (see
     * {@link #recordStarvation(ReentrantLock, String, long)}). The calling thread also becomes the
     * lock's recorded holder until it records giving its last hold back, and a hold still taken at
     * analysis is judged only for that thread, when it carries a non-empty name (see the class
     * description).
     *
     * @param lock the lock being recorded, tracked by identity rather than equality
     * @param threadName a label identifying the thread in the report
     */
    public void recordLockAcquired(ReentrantLock lock, String threadName) {
        if (lock == null) return;
        LockLeakDetector peer = leakReporter;
        if (peer != null) {
            peer.recordLockAcquired(lock, nameOf(lock));
        }
        LockInfo info = lockRegistry.get(lock);
        if (info != null) {
            info.recordAcquire(threadName);
        }
        Observed seen = observedFor(lock);
        seen.touch();
        if (lock.isHeldByCurrentThread()) {
            seen.holder.set(Thread.currentThread());
        }
        seen.observeAcquisition(lock, Thread.currentThread());
    }

    /**
     * Record a lock release.
     *
     * @param lock the lock being recorded, tracked by identity rather than equality
     * @param threadName a label identifying the thread in the report
     */
    public void recordLockReleased(ReentrantLock lock, String threadName) {
        if (lock == null) return;
        LockLeakDetector peer = leakReporter;
        if (peer != null) {
            peer.recordLockReleased(lock, nameOf(lock));
        }
        LockInfo info = lockRegistry.get(lock);
        if (info != null) {
            info.recordRelease(threadName);
        }
        Observed seen = observedFor(lock);
        seen.touch();
        // One hold or none left: the last one goes now (recorded before the unlock) or has gone
        // (recorded after it). More than one left is a hold this thread keeps, which is the
        // leaked re-entry, so the thread stays the recorded holder.
        if (lock.getHoldCount() <= 1) {
            seen.holder.compareAndSet(Thread.currentThread(), null);
        }
    }

    /**
     * Record a {@code tryLock} that timed out.
     *
     * <p>Context, not a finding: a timeout the caller handles is correct code, and whether the
     * {@code false} return was discarded cannot be seen from here ({@code TRY_LOCK_MISUSE} can see
     * it). The lock is remembered, printed with its timeout count, and checked at analysis for a
     * hold nobody gave back, which is the finding a timeout is most often the symptom of.
     *
     * @param lock the lock being recorded, tracked by identity rather than equality
     */
    public void recordLockTimeout(ReentrantLock lock) {
        if (lock == null) return;
        timeouts.merge(lock, 1, Integer::sum);
        observedFor(lock).touch();
    }

    /**
     * Record a wait the caller took for starvation, with no lock to check it against.
     *
     * <p>Context, not a finding (#608). Nothing here can ask a lock whether any thread was passed
     * over, and a wait's length alone is not evidence: a GC pause or a busy CI runner stretches
     * every wait (#575). Printed so the caller's observation is not lost; use
     * {@link #recordStarvation(ReentrantLock, String, long)} to have it judged. A wait of zero or
     * less is not a wait, so it is ignored.
     *
     * @param threadName a label identifying the thread in the report
     * @param waitTimeMs how long the thread waited, in milliseconds; ignored unless positive
     */
    public void recordStarvation(String threadName, long waitTimeMs) {
        if (waitTimeMs <= 0) return;
        locklessWaits.incrementAndGet();
        recordedWaits.add(threadName + " (waited " + waitTimeMs + "ms; no lock named, so nothing "
                + "could corroborate it)");
    }

    /**
     * Record a wait on {@code lock} that the caller took for starvation, to be judged against what
     * the lock showed.
     *
     * <p>Call it from the thread that waited, once it has the lock. It is a finding when this
     * detector saw that thread passed over by a barger: another thread recorded acquiring the lock
     * twice while this one stayed queued ({@link ReentrantLock#hasQueuedThread(Thread)} at each of
     * that thread's {@link #recordLockAcquired} calls). That is the mechanism of starvation on a
     * {@code ReentrantLock}: a non-fair {@code lock()}, or an untimed {@code tryLock()} on any lock,
     * takes a free lock ahead of the queue. A fair lock taken through {@code lock()} hands itself to
     * the longest waiter, so the same load there is never a finding. A wait with no barging seen is
     * printed as context: its length alone is not evidence (#575). No duration threshold is
     * applied. The waiting thread must have recorded against the lock (for example
     * {@link #registerLock}) before it queued, so that the barger's records can ask about it.
     *
     * @param lock the lock the thread waited for, tracked by identity rather than equality
     * @param threadName a label identifying the thread in the report
     * @param waitTimeMs how long the thread waited, in milliseconds; ignored unless positive
     * @since 1.12.1
     */
    public void recordStarvation(ReentrantLock lock, String threadName, long waitTimeMs) {
        if (lock == null || waitTimeMs <= 0) return;
        Observed seen = observedFor(lock);
        seen.touch();
        int barged = seen.timesBargedPast(Thread.currentThread());
        String lockName = nameOf(lock);
        if (barged > 0) {
            observedStarvation.add(threadName + " on " + lockName + ": waited " + waitTimeMs
                    + "ms, and another thread took the lock again " + barged
                    + " time(s) while it stayed queued");
        } else {
            recordedWaits.add(threadName + " on " + lockName + " (waited " + waitTimeMs
                    + "ms; nobody was seen barging past it"
                    + (lock.isFair() ? ", and a fair lock taken by lock() cannot be barged)" : ")"));
        }
    }

    /**
     * Analyze lock usage and return report.
     *
     * <p>Reads each known lock's state now, so call it once the threads that used the locks have
     * finished; the runner does.
     *
     * @return the findings this detector collected during the run
     */
    public ReentrantLockReport analyze() {
        Set<ReentrantLock> known = Collections.newSetFromMap(new IdentityHashMap<>());
        known.addAll(lockRegistry.keySet());
        known.addAll(timeouts.keySet());
        // The holder is read now, while it is the evidence, not when the report is printed.
        Map<ReentrantLock, String> held = new LinkedHashMap<>();
        Map<ReentrantLock, String> stillWorking = new LinkedHashMap<>();
        List<String> unjudgedHolds = new ArrayList<>();
        Set<Thread> platformThreads = null;
        for (ReentrantLock lock : known) {
            if (!lock.isLocked() || lock.isHeldByCurrentThread() || leftToLeakReporter(lock)) {
                continue;
            }
            Thread owner = LockOwners.ownerOf(lock);
            if (owner != null) {
                // The owner itself, read where the agent opened the lock's package (#855): a thread,
                // not a name, so an unnamed or ambiguously named holder is judged like any other.
                String byOwner = "Locked by thread " + ReportSections.threadLabel(owner);
                HolderState ownerState = stateOf(owner);
                if (ownerState == HolderState.WORKING) {
                    stillWorking.put(lock, byOwner + ", still running");
                } else {
                    held.put(lock, byOwner + (ownerState == HolderState.IDLE
                            ? ", now idle in its pool" : ", which has finished"));
                }
                continue;
            }
            String holder = ReentrantLockReport.holderOf(lock);
            String holderName = holderNameOf(lock);
            if (holderName == null) {
                stillWorking.put(lock, holder + ", holder could not be identified");
                continue;
            }
            if (platformThreads == null) {
                platformThreads = Thread.getAllStackTraces().keySet();
            }
            Observed seen = observed.get(lock);
            Thread recorded = seen != null ? seen.holder.get() : null;
            HolderState state = holderState(holderName, recorded, platformThreads,
                    seen != null ? seen.threads : Set.of());
            if (state == null) {
                stillWorking.put(lock, holder + ", a thread the detector cannot identify: "
                        + whyUnidentified(holderName, recorded));
                if (neverRecordedTaking(holderName, recorded)) {
                    unjudgedHolds.add(nameOf(lock) + ": " + holder + " at analysis, a thread that never "
                            + "recorded taking it, so the hold cannot be judged a leak; call "
                            + "recordLockAcquired(lock, threadName) on the thread that takes the lock");
                }
            } else if (state == HolderState.WORKING) {
                stillWorking.put(lock, holder + ", still running");
            } else {
                held.put(lock, holder + (state == HolderState.IDLE
                        ? ", now idle in its pool" : ", which has finished"));
            }
        }
        ReentrantLockReport report801 = new ReentrantLockReport(lockRegistry, timeouts, observedStarvation, recordedWaits,
                held, stillWorking, unjudgedHolds, locklessWaits.get());
        report801.fillStructuredViolations();
        return DetectorFailurePolicy.checkedReport(this, report801);
    }

    /** Where the thread holding a lock is when the run is analysed. */
    enum HolderState { GONE, IDLE, WORKING }

    /**
     * {@return where the thread the lock names as its holder is now, or {@code null} when the name
     * does not identify it}. {@link LockLeakDetector} asks the same question of a leak it counted
     * (#837), so the two cannot disagree about one hold.
     *
     * <p>The lock names its holder only by name, so the answer is the {@code recorded} thread's own
     * state, and only when the name can be nobody else's (#843, #848): it is not empty, since every
     * unnamed virtual thread is {@code ""}; it is the recorded thread's, since finding no live
     * platform thread of a name says nothing about a virtual one, which no scan can list; and no
     * other live thread carries it, whether a platform thread or one that recorded against the lock,
     * which is how a live virtual thread of the same name is seen (#855). A virtual thread that never
     * recorded against the lock and carries the recorded thread's non-empty name still passes, since
     * nothing at analysis can list it.
     *
     * @param holderName      the holder's name as {@link #holderNameOf} read it from the lock
     * @param recorded        the thread last recorded acquiring the lock while holding it, or
     *                        {@code null} when none was
     * @param platformThreads the live platform threads, read once per analysis and searched for
     *                        another thread with the holder's name
     * @param recordedThreads every thread that registered or recorded against the lock, virtual ones
     *                        included, searched the same way; empty when none did
     */
    static @Nullable HolderState holderState(String holderName, @Nullable Thread recorded,
                                             Set<Thread> platformThreads, Set<Thread> recordedThreads) {
        if (recorded == null || holderName.isEmpty() || !holderName.equals(recorded.getName())
                || anotherLiveThreadIsNamed(holderName, recorded, platformThreads)
                || anotherLiveThreadIsNamed(holderName, recorded, recordedThreads)) {
            return null;
        }
        return stateOf(recorded);
    }

    /** {@return where {@code holder}, known to be the thread holding a lock, is now} */
    static HolderState stateOf(Thread holder) {
        if (!holder.isAlive()) {
            return HolderState.GONE;
        }
        return idleInAPool(holder) ? HolderState.IDLE : HolderState.WORKING;
    }

    /**
     * {@return where the thread holding {@code lock} is now, read from the lock's owner, or
     * {@code null} when the owner cannot be read} (#855): only where the agent opened
     * {@code java.util.concurrent.locks}; {@link #holderState} judges by name otherwise.
     *
     * @param lock a lock that is held
     */
    static @Nullable HolderState ownerState(ReentrantLock lock) {
        Thread owner = LockOwners.ownerOf(lock);
        return owner == null ? null : stateOf(owner);
    }

    /** {@return whether a live thread among {@code threads} other than {@code recorded} is also named {@code name}} */
    private static boolean anotherLiveThreadIsNamed(String name, Thread recorded, Set<Thread> threads) {
        for (Thread thread : threads) {
            if (!thread.equals(recorded) && thread.isAlive() && name.equals(thread.getName())) {
                return true;
            }
        }
        return false;
    }

    /** {@return why {@link #holderState} could not tell who holds a lock named {@code holderName}} */
    private static String whyUnidentified(String holderName, @Nullable Thread recorded) {
        if (holderName.isEmpty()) {
            return "every unnamed virtual thread is named \"\"";
        }
        if (neverRecordedTaking(holderName, recorded)) {
            return "it never recorded taking the lock, and a virtual thread cannot be listed to see "
                    + "whether it is still running";
        }
        return "another live thread carries the same name";
    }

    /**
     * {@return whether the named holder of a lock is not the thread last recorded taking it, which
     * a {@code recordLockAcquired} call on the holder would settle}; an empty name identifies no one
     * whatever is recorded, so it is never this case
     */
    private static boolean neverRecordedTaking(String holderName, @Nullable Thread recorded) {
        return !holderName.isEmpty() && (recorded == null || !holderName.equals(recorded.getName()));
    }

    /**
     * {@return whether {@code thread} is waiting for its pool's next task, so the task that ran on it
     * has ended}
     */
    static boolean idleInAPool(Thread thread) {
        for (StackTraceElement frame : thread.getStackTrace()) {
            String cls = frame.getClassName();
            String method = frame.getMethodName();
            if (("java.util.concurrent.ThreadPoolExecutor".equals(cls) && "getTask".equals(method))
                    || ("java.util.concurrent.ForkJoinPool".equals(cls) && "awaitWork".equals(method))) {
                return true;
            }
        }
        return false;
    }

    /** {@return the holder's thread name as the lock describes it, or {@code null} if it does not} */
    static @Nullable String holderNameOf(ReentrantLock lock) {
        String described = lock.toString();
        String marker = "[Locked by thread ";
        int at = described.lastIndexOf(marker);
        return at >= 0 && described.endsWith("]")
                ? described.substring(at + marker.length(), described.length() - 1)
                : null;
    }

    /**
     * {@return whether {@link LockLeakDetector} already reports a leak on {@code lock} from the
     * forwarded counts, in which case the held lock is the same finding and is left to it}
     */
    private boolean leftToLeakReporter(ReentrantLock lock) {
        if (leakReporter == null) return false;
        LockInfo info = lockRegistry.get(lock);
        return info != null && info.isUnbalanced();
    }

    /**
     * Report class for ReentrantLock analysis.
     */
    public static class ReentrantLockReport {
        private final Map<ReentrantLock, LockInfo> lockRegistry;
        private final Map<ReentrantLock, Integer> timeouts;
        /** Starvations the lock corroborated. */
        private final Set<String> observedStarvation;
        /** Recorded waits nothing corroborated, printed as context. */
        private final Set<String> recordedWaits;
        /** Each lock held at analysis by a holder that stopped working, with that holder. */
        private final Map<ReentrantLock, String> heldLocks;
        /** Each lock held at analysis by a holder still working or not identified, printed as context. */
        private final Map<ReentrantLock, String> stillWorking;
        /** The holds among {@link #stillWorking} whose holder never recorded taking the lock (#816). */
        private final List<String> unjudgedHolds;
        /** How many recorded waits named no lock (#816). */
        private final int locklessWaits;

        /**
         * Creates a ReentrantLockReport with no held locks.
         *
         * <p>Kept for source compatibility. Since #589 a timeout is context rather than a finding,
         * and since #608 a recorded wait is a finding only when the lock corroborated it, which
         * this constructor cannot know; the threads passed here are printed as recorded waits, and
         * a report built this way has no issues.
         *
         * @param lockRegistry every registered lock and what was observed on it
         * @param timeoutLocks the locks whose timed acquisition failed, printed as context
         * @param starvationThreads the threads recorded as waiting, printed as context
         */
        public ReentrantLockReport(
            Map<ReentrantLock, LockInfo> lockRegistry,
            Set<ReentrantLock> timeoutLocks,
            Set<String> starvationThreads
        ) {
            this(lockRegistry, countOnce(timeoutLocks), Set.of(), starvationThreads, Map.of(), Map.of(),
                    List.of(), 0);
        }

        private ReentrantLockReport(
            Map<ReentrantLock, LockInfo> lockRegistry,
            Map<ReentrantLock, Integer> timeouts,
            Set<String> observedStarvation,
            Set<String> recordedWaits,
            Map<ReentrantLock, String> heldLocks,
            Map<ReentrantLock, String> stillWorking,
            List<String> unjudgedHolds,
            int locklessWaits
        ) {
            this.lockRegistry = Collections.unmodifiableMap(new HashMap<>(lockRegistry));
            this.timeouts = Collections.unmodifiableMap(new HashMap<>(timeouts));
            this.observedStarvation = Collections.unmodifiableSet(new HashSet<>(observedStarvation));
            this.recordedWaits = Collections.unmodifiableSet(new HashSet<>(recordedWaits));
            this.heldLocks = Collections.unmodifiableMap(new LinkedHashMap<>(heldLocks));
            this.stillWorking = Collections.unmodifiableMap(new LinkedHashMap<>(stillWorking));
            this.unjudgedHolds = List.copyOf(unjudgedHolds);
            this.locklessWaits = locklessWaits;
        }

        private static Map<ReentrantLock, Integer> countOnce(Set<ReentrantLock> locks) {
            Map<ReentrantLock, Integer> counted = new HashMap<>();
            for (ReentrantLock lock : locks) {
                counted.put(lock, 1);
            }
            return counted;
        }

        /**
         * {@return whether a lock was left held by a holder that stopped working, or a starvation
         * was corroborated by the lock}
         */
        public boolean hasIssues() {
            return !heldLocks.isEmpty() || !observedStarvation.isEmpty();
        }

        /**
         * {@return the notes that ask the caller to change a recording: one per lock held at
         * analysis by a thread that never recorded taking it, and one counting the waits recorded
         * with no lock named}
         *
         * <p>Each is something this detector could have judged had it been recorded differently:
         * the hold with {@code recordLockAcquired} on the holder, the waits with
         * {@link ReentrantLockDetector#recordStarvation(ReentrantLock, String, long)}. The runner
         * logs these when {@link #hasIssues()} is {@code false}, since the report itself is printed
         * only when it has a finding (#816). A holder still running, a wait the lock did not
         * corroborate and a {@code tryLock()} timeout are background, and stay in the report text.
         *
         * @since 1.12.3
         */
        public List<String> notes() {
            if (locklessWaits == 0) {
                return unjudgedHolds;
            }
            List<String> notes = new ArrayList<>(unjudgedHolds);
            notes.add(locklessWaits + " wait(s) recorded with recordStarvation(threadName, waitTimeMs), "
                    + "which names no lock, so none could be judged; pass the lock, "
                    + "recordStarvation(lock, threadName, waitTimeMs), to have a thread seen barging "
                    + "past the waiter confirm starvation");
            return notes;
        }

        /**
         * Registry lookup that always yields a non-null {@code LockInfo}.
         *
         * <p>Nothing requires a {@code record*} call's subject to have been passed to the matching
         * {@code register*} first — no precondition, no runtime check — and the two are written at
         * different places in a test. When the registration is missed the lookup returns
         * {@code null} and dereferencing it threw out of {@code toString()}. That NPE never reached
         * the user: {@code DetectorRegistry.ifIssue} catches it so one detector cannot discard the
         * whole sweep, so the finding was simply dropped and the report the user needed never
         * appeared. A placeholder keeps the finding and says plainly which subject was not
         * registered.
         */
        private LockInfo infoFor(ReentrantLock lock) {
            LockInfo info = lockRegistry.get(lock);
            return info != null ? info : new LockInfo("<unregistered lock>");
        }

        /** {@return who holds {@code lock}, as the lock itself describes it, e.g. "Locked by thread x"} */
        static String holderOf(ReentrantLock lock) {
            String described = lock.toString();
            int open = described.lastIndexOf("[Locked by thread ");
            if (open < 0) {
                open = described.lastIndexOf('[');
            }
            return open >= 0 && described.endsWith("]")
                    ? described.substring(open + 1, described.length() - 1)
                    : "locked";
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
            for (Map.Entry<ReentrantLock, String> held : heldLocks.entrySet()) {
                structuredViolations.add(new Violation("ReentrantLock", severity,
                        infoFor(held.getKey()).name + " (" + held.getValue() + ", at analysis): still held",
                        List.of(), Map.of(), Instant.now()));
            }
            for (String starved : sortedCopy(observedStarvation)) {
                structuredViolations.add(new Violation("ReentrantLock", severity,
                        "Thread " + starved + ": starved, barging seen on the lock",
                        List.of(), Map.of(), Instant.now()));
            }
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder();
            sb.append("REENTRANTLOCK ISSUES DETECTED:\n");

            if (!heldLocks.isEmpty()) {
                sb.append("  Lock Still Held At Analysis:\n");
                heldLocks.forEach((lock, holder) -> sb.append("    - ").append(infoFor(lock).name)
                        .append(" (").append(holder).append(", at analysis)\n"));
                sb.append("""
  Why: A ReentrantLock is released only when every lock() has its unlock(). A hold nobody gave back,
       from an exception path with no finally or a helper that re-enters the lock and never releases
       the extra hold, parks every later caller of lock() forever and makes every tryLock() time out.
  Fix: Pair each lock() with exactly one unlock() in a finally block directly after it; a helper
       that runs under the caller's lock should not acquire the lock again
""");
            }

            if (!observedStarvation.isEmpty()) {
                sb.append("  Lock Starvation (barging seen on the lock):\n");
                for (String starved : sortedCopy(observedStarvation)) {
                    sb.append("    - Thread ").append(starved).append("\n");
                }
                sb.append("""
  Why: A non-fair lock() or an untimed tryLock() takes a free lock ahead of the threads already
       queued for it, so a thread that keeps losing that race can wait arbitrarily long or never
       acquire the lock at all.
  Fix: Construct with new ReentrantLock(true) and acquire with lock() or a timed tryLock() for FIFO
       hand-off; or shorten the critical section so the barging thread holds the lock less often
""");
            }

            if (!hasIssues()) {
                sb.append("  No ReentrantLock issues detected.\n");
            }

            if (!stillWorking.isEmpty()) {
                sb.append("  Context - locks held at analysis, not judged:\n");
                stillWorking.forEach((lock, holder) -> sb.append("    - ").append(infoFor(lock).name)
                        .append(" (").append(holder).append(")\n"));
                sb.append("""
       A holder still running may yet release the lock. The lock names its holder only by name, so a
       hold is judged only for the named thread recorded taking it (recordLockAcquired), and is a
       leak once that thread has finished or gone back to its pool.
""");
            }

            if (!recordedWaits.isEmpty()) {
                sb.append("  Context - recorded waits the lock did not corroborate (not a finding on their own):\n");
                for (String wait : sortedCopy(recordedWaits)) {
                    sb.append("    - ").append(wait).append("\n");
                }
                sb.append("""
       A wait's length is not evidence of starvation: a GC pause or a loaded machine stretches every
       wait, and a queue behind a slow critical section is contention.
""");
            }

            if (!timeouts.isEmpty()) {
                sb.append("  Context - tryLock() timeouts (not a finding on their own):\n");
                Set<String> lines = new LinkedHashSet<>();
                timeouts.forEach((lock, count) -> lines.add("    - " + infoFor(lock).name
                        + ": " + count + " timed out\n"));
                lines.forEach(sb::append);
                sb.append("""
       A timed-out tryLock() that backs off is correct. One whose false return is discarded, so the
       critical section runs without the lock, is a defect TRY_LOCK_MISUSE reports.
""");
            }

            return sb.toString();
        }

        private static List<String> sortedCopy(Set<String> lines) {
            List<String> sorted = new ArrayList<>(lines);
            Collections.sort(sorted);
            return sorted;
        }
    }

    /**
     * What one lock showed at record time.
     *
     * <p>{@link #threads} is every thread that recorded against the lock, which is who
     * {@link ReentrantLock#hasQueuedThread(Thread)} can be asked about (the lock does not list its
     * queue publicly).
     */
    private static final class Observed {
        final Set<Thread> threads = ConcurrentHashMap.newKeySet();
        /**
         * The thread last recorded acquiring the lock while it held it, until it records giving
         * its last hold back. The lock itself names its owner only by name.
         */
        final AtomicReference<@Nullable Thread> holder = new AtomicReference<>();
        /** Per queued thread, who acquired ahead of it during its current wait. Guarded by this. */
        // Declared as IdentityHashMap so no reader takes it for an equals map (Error Prone IdentityHashMapUsage).
        @SuppressWarnings("PMD.LooseCoupling")
        private final IdentityHashMap<Thread, Set<Thread>> passedOverBy = new IdentityHashMap<>();
        /** Per thread, how many times a thread that had already acquired ahead of it did so again. Guarded by this. */
        @SuppressWarnings("PMD.LooseCoupling") // as above
        private final IdentityHashMap<Thread, Integer> bargedPast = new IdentityHashMap<>();

        void touch() {
            threads.add(Thread.currentThread());
        }

        /** Called by {@code acquirer} while it holds {@code lock}. */
        void observeAcquisition(ReentrantLock lock, Thread acquirer) {
            boolean anyQueued = lock.hasQueuedThreads();
            synchronized (this) {
                if (!anyQueued) {
                    // Every wait in progress has ended: nobody is queued any more.
                    passedOverBy.clear();
                    return;
                }
                for (Thread thread : threads) {
                    // Thread keeps Object's equality, so equals is identity here.
                    if (thread.equals(acquirer) || !lock.hasQueuedThread(thread)) {
                        passedOverBy.remove(thread); // not waiting now, so a later wait starts fresh
                        continue;
                    }
                    Set<Thread> ahead = passedOverBy.computeIfAbsent(thread,
                            waiting -> Collections.newSetFromMap(new IdentityHashMap<>()));
                    if (!ahead.add(acquirer)) {
                        bargedPast.merge(thread, 1, Integer::sum);
                    }
                }
            }
        }

        synchronized int timesBargedPast(Thread thread) {
            return bargedPast.getOrDefault(thread, 0);
        }
    }

    /**
     * Internal lock information.
     */
    static class LockInfo {
        final String name;
        int acquireCount = 0;
        int releaseCount = 0;
        @Nullable String lastHolder = null;

        LockInfo(String name) {
            this.name = name;
        }

        synchronized void recordAcquire(String threadName) {
            acquireCount++;
            lastHolder = threadName;
        }

        synchronized void recordRelease(String threadName) {
            releaseCount++;
            if (lastHolder != null && lastHolder.equals(threadName)) {
                lastHolder = null;
            }
        }

        synchronized boolean isUnbalanced() {
            return acquireCount > releaseCount;
        }
    }
}
