package se.deversity.asynctest.diagnostics;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What {@link AtomicityValidator} asks of a field's accesses, answered from the records alone: which locks they shared, who wrote,
 * and in what order. A round is one round of one object; a history is everything recorded for the field.
 */
final class RoundRules {

    private RoundRules() { }

    /**
     * {@return the round without the reads that only asked whether the field names their own thread, where the answer is
     * right whatever they overlap (#2292)}
     *
     * <p>{@code owner == Thread.currentThread()} is how a reentrant lock that keeps its owner in a plain field, as
     * {@code AbstractQueuedSynchronizer} does, finds out that a thread has it already. No store of another thread's
     * reference or of {@code null} makes the answer yes, and the reader's own stores come in its own order. A store by
     * another thread that names the reader does decide the answer, so then its question stays in the round.
     */
    static List<FieldAccessRecord> withoutQuestionsOfItself(List<FieldAccessRecord> round) {
        if (round.stream().noneMatch(FieldAccessRecord::asksForItself)) {
            return round;
        }
        Map<Integer, Set<Long>> storedBy = new HashMap<>();
        for (FieldAccessRecord access : round) {
            if (access.write && access.storedIdentity != 0) {
                storedBy.computeIfAbsent(access.storedIdentity, thread -> new HashSet<>()).add(access.threadId);
            }
        }
        List<FieldAccessRecord> kept = new ArrayList<>(round.size());
        for (FieldAccessRecord access : round) {
            if (!access.asksForItself()
                    || !Set.of(access.threadId).containsAll(storedBy.getOrDefault(access.storedIdentity, Set.of()))) {
                kept.add(access);
            }
        }
        return kept;
    }

    /** {@return whether some thread in the round read the field and never wrote it} */
    static boolean aReaderThatNeverWrote(List<FieldAccessRecord> accesses) {
        Set<Long> writers = new HashSet<>();
        for (FieldAccessRecord access : accesses) {
            if (access.write) {
                writers.add(access.threadId);
            }
        }
        if (writers.isEmpty()) {
            return false;
        }
        for (FieldAccessRecord access : accesses) {
            if (!access.write && !writers.contains(access.threadId)) {
                return true;
            }
        }
        return false;
    }

    /** {@return how many distinct threads wrote in {@code accesses}} */
    static int writerThreads(List<FieldAccessRecord> accesses) {
        Set<Long> writers = new HashSet<>();
        for (FieldAccessRecord access : accesses) {
            if (access.write) {
                writers.add(access.threadId);
            }
        }
        return writers.size();
    }

    /**
     * {@return whether {@code instance}'s post-publication accesses span more than one round}
     *
     * <p>The corroboration the construction excuse (#312) needs before it may touch anything.
     * Rounds are ordered by the harness, so a receiver that keeps being accessed in rounds after
     * the one that built it is demonstrably a publication that held. Everything inside a single
     * round could equally be two threads racing over an inconsistent lockset, and stays judged
     * exactly as it always was.
     */
    static boolean spansLaterRounds(List<FieldAccessRecord> history, long instance) {
        long firstEpoch = Long.MIN_VALUE;
        for (FieldAccessRecord access : history) {
            if (access.instanceKey != instance || access.exclusivePhase) {
                continue;
            }
            if (firstEpoch == Long.MIN_VALUE) {
                firstEpoch = access.epoch;
            } else if (access.epoch != firstEpoch) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@return whether some lock was held at every post-publication access to {@code instance}}
     *
     * <p>The streamed intersection cannot answer this: it folded the construction accesses in as
     * they arrived. Recomputed here from the records, with the same resolution the streamed set
     * uses, this is what lets netty build a chunk's metadata under the arena lock and serve it
     * under the chunk's own {@code runsAvailLock} — two locksets that never intersect, and no
     * race, because the construction half is excused (#312) and the serving half agrees with
     * itself.
     */
    static boolean postShareAccessesShareALock(List<FieldAccessRecord> history,
                                                       long instance) {
        int[] common = null;
        for (FieldAccessRecord access : history) {
            if (access.instanceKey != instance || access.exclusivePhase) {
                continue;
            }
            if (locksUnknown(access)) {
                return false;
            }
            int[] held = heldLocksOf(access);
            if (held.length == 0) {
                return false;
            }
            if (common == null) {
                common = held;
                continue;
            }
            common = Lockset.intersect(common, held);
            if (common.length == 0) {
                return false;
            }
        }
        return common != null && common.length > 0;
    }

    /**
     * {@return whether the receiver changed hands through observed takes, and each owner guarded
     * it consistently} (#555)
     *
     * <p>{@link #postShareAccessesShareALock} asks for one lock across every post-publication
     * access, which an object that moves between owners cannot satisfy: each owner brings its own
     * lock. This asks for the same thing per ownership generation instead, and only once at least
     * one take has been seen, so a lock that simply changes with no take in between keeps
     * reporting. Accesses a taker made while the object was still exclusive to it are exclusion by
     * the take and need no lock, and so do the builder's construction accesses, because the take
     * that follows them corroborates the hand-off the construction phase assumed.
     */
    static boolean everyOwnershipGenerationAgreesOnALock(List<FieldAccessRecord> history,
                                                                 long instance) {
        boolean taken = false;
        for (FieldAccessRecord access : history) {
            if (access.instanceKey == instance && access.generation > 0) {
                taken = true;
                break;
            }
        }
        if (!taken) {
            return false;
        }
        Map<Integer, int[]> commonPerGeneration = new HashMap<>();
        for (FieldAccessRecord access : history) {
            if (access.instanceKey != instance) {
                continue;
            }
            // Exclusive accesses need no lock. A taker's are exclusive by the take; the builder's
            // are exclusive by construction, and an observed take afterwards corroborates that the
            // object left the builder through a hand-off, as later rounds do for #312.
            if (access.exclusivePhase) {
                continue;
            }
            if (locksUnknown(access)) {
                return false;
            }
            int[] held = heldLocksOf(access);
            if (held.length == 0) {
                return false;
            }
            int[] previous = commonPerGeneration.get(access.generation);
            int[] common = previous == null ? held : Lockset.intersect(previous, held);
            if (common.length == 0) {
                return false;
            }
            commonPerGeneration.put(access.generation, common);
        }
        return true;
    }

    /**
     * {@return whether no lock was held at every access of one round's group, across both models}
     *
     * <p>The per-round counterpart of {@link FieldGuard#sawUnguardedAccess()}, recomputed from the
     * records: owner-aware accesses contribute the locks probed at the access, agent-fed ones the
     * locks their fingerprint and carried monitors resolve to, intersected into one common set so a
     * round mixing both paths requires a lock shared by all of them. An access that carried no
     * lock information at all is unguarded.
     */
    static boolean noLockCoveredTheRound(List<FieldAccessRecord> round) {
        int[] common = null;
        for (FieldAccessRecord access : round) {
            int[] held;
            if (access.ownerKnown) {
                held = access.ownerLocks != null ? access.ownerLocks : HeldLocks.NONE;
            } else if (locksUnknown(access)) {
                return true;
            } else {
                held = heldLocksOf(access);
            }
            common = common == null ? held : Lockset.intersect(common, held);
            if (common.length == 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@return whether some lock was held at every write of one round's group}
     *
     * <p>The per-round counterpart of the write lockset {@link FieldGuard#isSafePublication}
     * streams, recomputed from the records with the same resolution. A write that carried no
     * fingerprint, owner-aware or unmodelled, says nothing about the locks it held, so it ends
     * the answer here rather than being skipped. A group with no write has nothing to publish.
     */
    static boolean everyWriteOfTheRoundSharedALock(List<FieldAccessRecord> round) {
        int[] common = null;
        for (FieldAccessRecord access : round) {
            if (!access.write) {
                continue;
            }
            if (locksUnknown(access)) {
                return false;
            }
            int[] held = heldLocksOf(access);
            common = common == null ? held : Lockset.intersect(common, held);
            if (common.length == 0) {
                return false;
            }
        }
        return common != null;
    }

    /**
     * {@return whether this access carried nothing to say which locks it held}: neither a
     * fingerprint nor, for an owner-aware access, the locks probed at it (#1500)
     */
    static boolean locksUnknown(FieldAccessRecord access) {
        return !access.ownerKnown && access.fingerprint == FieldAccessRecord.UNMODELLED;
    }

    /**
     * {@return the resolved lock ids this access held, the carried monitors included}; for an
     * owner-aware access, the locks probed at it, the owner's monitor among them (#1500)
     */
    private static int[] heldLocksOf(FieldAccessRecord access) {
        if (access.ownerKnown) {
            return access.ownerLocks != null ? access.ownerLocks : HeldLocks.NONE;
        }
        int[] members;
        if (access.fingerprint == 0L || access.fingerprint == FieldAccessRecord.UNMODELLED) {
            members = HeldLocks.NONE;
        } else {
            int[] registered = HeldLocks.members(access.fingerprint);
            members = registered != null ? registered
                    : new int[] {Lockset.opaque(access.fingerprint)};
        }
        if (access.ownMonitor == 0 && access.methodMonitor == 0) {
            return members;
        }
        // The same union the streamed lockset takes, so a monitor the members already name, or a
        // method monitor that is the receiver's own, is counted once here as it is there (#605).
        return Lockset.union(members, access.ownMonitor, access.methodMonitor);
    }

    /**
     * The safe half of double-checked locking, recognised per instance (#311): every write to
     * the field held a consistent lock, and the field demonstrated the confirming shape — an
     * unlocked read followed, on the same thread in the same round, by a read under one of the
     * locks the writes agree on. Spring's {@code ConcurrentReferenceHashMap} reads a segment's
     * {@code resizeThreshold} without the lock as a hint of whether restructuring is worth it,
     * and every path that acts re-reads it under the lock first; the paths that decide "do
     * nothing" leave no trace, which is why the confirmation is asked for once per instance
     * rather than after every hint.
     *
     * <p>Two directions deliberately stay findings: a field whose unlocked read is never
     * re-established under the write lock (the hint is the decision), and a field whose later
     * access under the lock is a write rather than a read (act-on-hint without re-checking).
     * One more case is excused with no confirmation needed: every read held at least one of
     * the locks every write held. Writers all holding {@code {A, B}} while one reader holds
     * {@code A} and another {@code B} collapses the plain intersection, yet every pairing is
     * mutually excluded.
     *
     * <p>The confirming read excuses a hint, and a plain reference is no hint (#1154). A reader that
     * finds it non-null returns or dereferences it without ever reaching the recheck, and with no
     * {@code volatile} it may see a partly built object. So a non-volatile field whose writes store
     * a reference keeps its finding unless every read held a write lock. A write the weaver could
     * not name stores 0 and keeps the excuse, which errs towards silence as every excuse here does.
     *
     * <p>The streamed write lockset spans the whole run, so a different lock in each round
     * empties it although the harness orders the rounds; once it has, each round's own writes
     * name the locks that round's reads are judged against, as {@link FieldGuard#isSafePublication}
     * does for the safe-publication excuse (#781). A round whose writes share no lock ends the
     * answer, and a round with no write has no writer for its reads to race.
     */
    static boolean hintReadsConfirmedUnderTheWriteLock(List<FieldAccessRecord> history,
                                                               long instance, FieldGuard locks,
                                                               boolean constructionExcused) {
        int[] runWide = locks.writeLockSurvivors();
        Map<Long, int[]> perRound = runWide.length == 0
                ? writeLocksPerRound(history, instance, constructionExcused)
                : null;
        if (perRound != null && perRound.isEmpty()) {
            return false;
        }
        List<Integer> uncoveredReads = new ArrayList<>();
        for (int i = 0; i < history.size(); i++) {
            FieldAccessRecord access = history.get(i);
            if (access.instanceKey != instance
                    || (access.exclusivePhase && constructionExcused)) {
                continue;
            }
            if (locksUnknown(access)) {
                return false;
            }
            int[] writeLocks = perRound == null ? runWide : perRound.get(access.epoch);
            if (access.write || writeLocks == null || heldOneOf(access, writeLocks)) {
                continue;
            }
            uncoveredReads.add(i);
        }
        if (uncoveredReads.isEmpty()) {
            // Every access held one of the locks every write held; the intersection collapsed
            // only because different accesses chose different members of the write set.
            return true;
        }
        if (!locks.isVolatileField() && storesAReference(history, instance)) {
            return false;
        }
        // One pass from the end, remembering which thread and round has a confirming read still
        // to come. Asking that of the rest of the history for each hint took reads times history:
        // 420 s past a run's budget on Cojen Tupl (#1865). A hint and its confirmation share a
        // round, so they are judged against the same write locks.
        boolean[] uncovered = new boolean[history.size()];
        for (int at : uncoveredReads) {
            uncovered[at] = true;
        }
        Set<ThreadRound> confirmedAfter = new HashSet<>();
        for (int i = history.size() - 1; i >= 0; i--) {
            FieldAccessRecord access = history.get(i);
            ThreadRound key = new ThreadRound(access.threadId, access.epoch);
            if (uncovered[i] && confirmedAfter.contains(key)) {
                return true;
            }
            int[] writeLocks = perRound == null ? runWide : perRound.get(access.epoch);
            if (access.instanceKey == instance && !access.write
                    && !(access.exclusivePhase && constructionExcused)
                    && writeLocks != null && heldOneOf(access, writeLocks)) {
                confirmedAfter.add(key);
            }
        }
        return false;
    }

    /** A thread in one round, the scope a hint read is confirmed within (#1865). */
    private record ThreadRound(long thread, long round) {
    }

    /**
     * {@return whether every conflicting pair in {@code trace} is covered by an edge or a lock}
     *
     * <p>Neither rule above sees this shape alone: workers write under one lock and the thread that
     * joined them reads with none. No lock covers the round, and the writes have no edge between
     * them because a monitor is not one, yet every pair is safe. Being a pairwise question it cannot
     * use {@link HappensBefore#everyConflictOrdered}'s last-write shortcut: that rests on the clocks
     * being transitive, and a pair covered by a lock adds nothing to a clock. So each access is held
     * against the latest access of each thread under each set of locks. Within one of those, an
     * earlier access is ordered before the latest by program order and holds the same locks, so it
     * adds nothing.
     */
    static boolean everyConflictOrderedOrLocked(List<FieldAccessRecord> trace) {
        List<FieldAccessRecord> latest = new ArrayList<>();
        for (FieldAccessRecord access : trace) {
            if (locksUnknown(access)) {
                return false;
            }
            boolean replaced = false;
            for (int i = 0; i < latest.size(); i++) {
                FieldAccessRecord earlier = latest.get(i);
                if (conflictUncovered(earlier, access)) {
                    return false;
                }
                if (earlier.threadId == access.threadId && earlier.write == access.write
                        && sameLocks(earlier, access)) {
                    latest.set(i, access);
                    replaced = true;
                }
            }
            if (!replaced) {
                latest.add(access);
            }
        }
        return true;
    }

    /** {@return whether two accesses from two threads conflict with neither edge nor common lock} */
    private static boolean conflictUncovered(FieldAccessRecord earlier, FieldAccessRecord later) {
        if (earlier.threadId == later.threadId || !(earlier.write || later.write)) {
            return false;
        }
        return !HappensBefore.ordered(earlier.orderThread(), earlier.orderStamp(),
                        later.orderThread(), later.orderStamp())
                && Lockset.intersect(heldLocksOf(earlier), heldLocksOf(later)).length == 0;
    }

    private static boolean sameLocks(FieldAccessRecord one, FieldAccessRecord other) {
        return one.fingerprint == other.fingerprint && one.ownMonitor == other.ownMonitor
                && one.methodMonitor == other.methodMonitor && one.ownerKnown == other.ownerKnown
                && java.util.Arrays.equals(one.ownerLocks, other.ownerLocks);
    }

    /** {@return whether some write to {@code instance} in {@code history} stored a named reference} */
    private static boolean storesAReference(List<FieldAccessRecord> history, long instance) {
        for (FieldAccessRecord access : history) {
            if (access.instanceKey == instance && access.write && access.storedIdentity != 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@return the locks every write of {@code instance} held, per round; empty when some round's
     * writes share none or there is no write at all}
     *
     * <p>The per-round counterpart of {@link FieldGuard#writeLockSurvivors()}, with the same
     * resolution and the same rule as {@link #everyWriteOfTheRoundSharedALock}: a write that
     * carried no fingerprint says nothing about its locks and ends the answer.
     */
    private static Map<Long, int[]> writeLocksPerRound(List<FieldAccessRecord> history,
                                                       long instance, boolean constructionExcused) {
        Map<Long, int[]> perRound = new HashMap<>();
        for (FieldAccessRecord access : history) {
            if (access.instanceKey != instance || !access.write
                    || (access.exclusivePhase && constructionExcused)) {
                continue;
            }
            if (locksUnknown(access)) {
                return Map.of();
            }
            int[] held = heldLocksOf(access);
            int[] previous = perRound.get(access.epoch);
            int[] common = previous == null ? held : Lockset.intersect(previous, held);
            if (common.length == 0) {
                return Map.of();
            }
            perRound.put(access.epoch, common);
        }
        return perRound;
    }

    /**
     * {@return whether this access held at least one of {@code writeLocks}}
     *
     * <p>One is enough: {@code writeLocks} is the intersection over every write, so each member
     * was held at each write, and an access holding any member is mutually excluded against all
     * of them.
     */
    private static boolean heldOneOf(FieldAccessRecord access, int[] writeLocks) {
        if (access.ownerKnown) {
            // The locks probed at the access, the owner's monitor among them (#1500).
            for (int hash : heldLocksOf(access)) {
                if (Lockset.contains(writeLocks, hash)) {
                    return true;
                }
            }
            return false;
        }
        if (access.ownMonitor != 0 && Lockset.contains(writeLocks, access.ownMonitor)) {
            return true;
        }
        if (access.methodMonitor != 0
                && Lockset.contains(writeLocks, access.methodMonitor)) {
            return true;
        }
        if (access.fingerprint == 0L || access.fingerprint == FieldAccessRecord.UNMODELLED) {
            return false;
        }
        int[] members = HeldLocks.members(access.fingerprint);
        if (members == null) {
            return Lockset.contains(writeLocks,
                    Lockset.opaque(access.fingerprint));
        }
        for (int hash : members) {
            if (Lockset.contains(writeLocks, hash)) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@return whether any write in this field's history carried the identity of what it stored}
     *
     * <p>The discriminator that lets the identity-0 group reach the per-instance excuses at all
     * (#337). Identity 0 is two different situations wearing the same number: a static field,
     * whose receiver does not exist, and an access recorded without a receiver, whose receiver is
     * merely unknown. Only the first can produce a non-zero stored identity, because only the
     * weaver reports one and the weaver always supplies a real receiver for an instance access.
     *
     * <p>Being evidence-gated is what keeps this conservative in the direction that matters. The
     * excuses can now silence a static single-check cache, but only for a run where the agent
     * actually observed what was published; with nothing observed, the group keeps reporting
     * exactly as it did before, which is what every caller that predates the value evidence gets.
     *
     * @param history every access recorded for the field
     */
    static boolean carriesPublishedValueEvidence(List<FieldAccessRecord> history) {
        for (FieldAccessRecord access : history) {
            if (access.write && access.identity == 0 && access.storedIdentity != 0) {
                return true;
            }
        }
        return false;
    }
}
