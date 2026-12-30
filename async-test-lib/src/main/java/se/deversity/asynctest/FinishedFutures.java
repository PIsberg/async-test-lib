package se.deversity.asynctest;

import java.lang.ref.WeakReference;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReferenceArray;

import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.AgentHandOffHooks.Handed;
import se.deversity.asynctest.AgentHandOffHooks.Submissions;
import se.deversity.asynctest.diagnostics.CompletableFutureCompleteUnderLockDetector;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.HeldLocks;
import se.deversity.asynctest.diagnostics.WeakInstances;

/**
 * How the work behind a future finished, for whichever thread finds the future done (#2278). The thread that
 * handed the work over remembers its own futures ({@link Submissions}); any other finds them here.
 *
 * <p>Each future is in the one slot its identity hash names: a table of a fixed size, so a submission costs
 * three small objects and no map entry. A slot keeps the {@value #KEPT_PER_SLOT} newest futures that were not
 * collected. One that more of them pushed out orders nobody on another thread any more, and what such a thread
 * reads of its work looks like a race; with one place in each slot, any later future had a chance of 1 in 4,096
 * to do that (#2356). A slot is read only for the very future asked about, so two that share a hash are never
 * taken for one another.
 */
final class FinishedFutures {

    /** How many futures one slot of the table keeps. */
    static final int KEPT_PER_SLOT = 8;

    /** The newest first in each slot. An array here is never changed but replaced. */
    private static final AtomicReferenceArray<Outcome @Nullable []> TABLE = new AtomicReferenceArray<>(4096);

    private FinishedFutures() { }

    private static int slotOf(Object future) {
        return System.identityHashCode(future) & (TABLE.length() - 1);
    }

    /**
     * The woven calls that may make a future done and have not returned yet, by the future's identity hash. An array
     * here is never changed but replaced, by a new empty one too, so whoever finds the same one twice knows that no
     * call began or returned in between. Not a count of calls: one that lasts, a program that runs inside a
     * {@code complete}, would leave every future that shares its place unsettled.
     */
    private static final AtomicReferenceArray<Completion @Nullable []> UNDER_WAY = new AtomicReferenceArray<>(1024);

    static int placeOf(Object future) {
        return System.identityHashCode(future) & (UNDER_WAY.length() - 1);
    }

    private static void begins(Completion call, int place) {
        Completion[] before;
        Completion[] with;
        do {
            before = UNDER_WAY.get(place);
            with = before == null ? new Completion[1] : Arrays.copyOf(before, before.length + 1);
            with[with.length - 1] = call;
        } while (!UNDER_WAY.compareAndSet(place, before, with));
    }

    @SuppressWarnings("ReferenceEquality") // this very call
    private static void ends(Completion call, int place) {
        Completion[] before;
        Completion[] without;
        do {
            before = UNDER_WAY.get(place);
            int others = before == null ? 0 : before.length - 1; // the call is among them
            without = new Completion[others];
            for (int i = 0, kept = 0; kept < others; i++) {
                if (before[i] != call) { // NOPMD CompareObjectsWithEquals - identity
                    without[kept] = before[i];
                    kept++;
                }
            }
        } while (!UNDER_WAY.compareAndSet(place, before, without));
    }

    /** Keeps {@code outcome} for whoever finds {@code future} done. */
    static void remember(Object future, Outcome outcome) {
        outcome.future = new WeakReference<>(future);
        int slot = slotOf(future);
        Outcome[] there;
        do {
            there = TABLE.get(slot);
        } while (!TABLE.compareAndSet(slot, there, withFirst(outcome, future, there)));
    }

    /** {@return {@code outcome}, then the others whose future somebody may still ask about} */
    private static Outcome[] withFirst(Outcome outcome, Object future, Outcome @Nullable [] others) {
        if (others == null) {
            return new Outcome[] {outcome};
        }
        Outcome[] kept = new Outcome[Math.min(others.length + 1, KEPT_PER_SLOT)];
        kept[0] = outcome;
        int count = 1;
        for (Outcome other : others) {
            if (count < kept.length && !other.isOf(future) && !other.isOf(null)) {
                kept[count] = other;
                count++;
            }
        }
        return count == kept.length ? kept : Arrays.copyOf(kept, count);
    }

    private static @Nullable Outcome outcomeOf(Object future) {
        return in(TABLE.get(slotOf(future)), future);
    }

    private static @Nullable Outcome in(Outcome @Nullable [] slot, Object future) {
        if (slot != null) {
            for (Outcome outcome : slot) {
                if (outcome.isOf(future)) {
                    return outcome;
                }
            }
        }
        return null;
    }

    /**
     * How one future came to be done, or will. Holds neither the work nor, strongly, the future, so it keeps
     * nothing of the user's.
     *
     * <p>A task or a stage function that ended is a stamp. A future made of others, an {@code allOf}, a copy, a
     * stage whose function returned another or was never called, is the outcomes it {@link #follows}. The first
     * thread that finds the future done settles which it was, into one {@link Answer}, and the outcome lets go of
     * what it followed: a loop that joins each link of a chain it grows would walk all of it every time.
     */
    static final class Outcome {

        /** The future, once there is one: a stage function can end before the call that registered it returns. */
        private volatile @Nullable WeakReference<Object> future;

        private volatile HappensBefore.@Nullable Stamp finished;

        /**
         * What the thread had done whose woven call made the future done, {@code null} when what the future waits
         * for did (#2288). The two threads whose cancels raced are both told that theirs did, and count together.
         */
        private volatile HappensBefore.@Nullable Stamp madeDoneAfter;

        private volatile List<Outcome> follows = List.of();

        /** What a {@code completeAsync} handed over to make the future done, whatever that waits for (#2290). */
        private volatile @Nullable Work alsoBy;

        /** What a thread that found the future done made of all this, for good; set before {@link #follows} is dropped. */
        private volatile @Nullable Answer answer;

        /** As {@link #answer}, while some of what the future came of is still {@link Answer#open}. */
        private volatile @Nullable Answer soFar;

        /**
         * What holds for the future since a woven {@code obtrude} on it, done already, replaced its result. What
         * followed it keeps this outcome.
         */
        private volatile @Nullable Outcome replacedBy;

        /**
         * The last run of a periodic task, which leaves its future as it was, or the schedule of one that has not run, once
         * or over and over; {@code null} for any other future.
         */
        private volatile @Nullable LastRun lastRun;

        /** Whether one of {@link #follows} is enough, as for an {@code anyOf}. */
        private final boolean any;

        Outcome(boolean any) {
            this.any = any;
        }

        /** Says what the future waits for from here on. */
        void follow(List<Outcome> next) {
            follows = next;
        }

        /** Says that {@code work} makes the future done too, unless something else does first. */
        synchronized void alsoBy(Outcome work) {
            alsoBy = new Work(work, alsoBy);
        }

        /** {@return whether some work ended before the future was done, and so may be what made it so} */
        private boolean hasFinished() {
            if (finished != null) {
                return true;
            }
            for (Work one = alsoBy; one != null; one = one.earlier()) {
                if (one.outcome().finished != null) {
                    return true;
                }
            }
            return false;
        }

        /** {@return what the future waits for} */
        List<Outcome> follows() {
            return follows;
        }

        /**
         * Publishes the stamp the work finished with, before its future completes. When the future is done
         * already, a {@code cancel}, a timeout or a {@code complete} did that, and whoever sees it done knows
         * nothing of what this work did, unless the work itself did it: that call released then.
         *
         * @return whether the work is what makes its future done
         */
        boolean finishedWith(HappensBefore.Stamp stamp) {
            Object known = future();
            if (known != null && isKnownDone(known)) {
                return false;
            }
            finished = stamp;
            return true;
        }

        /**
         * Says that a run of the periodic task behind the future ended, or that it was scheduled. {@code pool} cancels it
         * when that is shut down.
         */
        void ranUntil(HappensBefore.Stamp ended, WeakReference<ExecutorService> pool) {
            lastRun = new LastRun(ended, pool);
        }

        private @Nullable Object future() {
            WeakReference<Object> known = future;
            return known == null ? null : known.get();
        }

        /** {@return whether {@code asked} is the future, or whether that was collected, for {@code null}} */
        private boolean isOf(@Nullable Object asked) {
            WeakReference<Object> known = future;
            return known != null && known.refersTo(asked);
        }

        /** {@return whether the future is done, or was collected, which one still to be done by its work is not} */
        private boolean isOver() {
            WeakReference<Object> known = future;
            if (known == null) {
                return false;
            }
            Object still = known.get();
            return still == null || isKnownDone(still) || isDoneMinimalStage(still);
        }

        /**
         * {@return what the thread had done whose woven call made {@code known} done, {@code null} when none did or
         * it cannot be told} A thread may see the future done before that call returns, and says so after it: a
         * function that depends on the future runs inside the call.
         *
         * @param calls the calls under way at the future's place
         */
        @SuppressWarnings("ReferenceEquality") // a call on this very future
        private HappensBefore.@Nullable Stamp madeDoneAfter(@Nullable Object known, Completion @Nullable [] calls) {
            HappensBefore.Stamp after = madeDoneAfter;
            if (after != null || known == null || calls == null) {
                return after;
            }
            for (Completion call : calls) {
                if (call.future == known && call.gaveItsValueTo(known) // NOPMD CompareObjectsWithEquals - identity
                        && !wasPassedOn(call)) {
                    after = HappensBefore.merged(after, call.before);
                }
            }
            // The work may have returned the very same object, an empty list say. It says it ended before the future is done.
            return after != null && hasFinished() ? null : after;
        }

        /** {@return whether a future this one waits for is done with the very value of {@code call}} A copy passes it on. */
        private boolean wasPassedOn(Completion call) {
            for (Outcome one : follows) {
                Object source = one.future();
                if (source != null && call.gaveItsValueTo(source)) {
                    return true;
                }
            }
            return false;
        }

        /** {@return whether the future is known not to be done yet} */
        private boolean isPending() {
            if (answer != null) {
                return false;
            }
            Object known = future();
            return known != null && isKnownUndone(known);
        }

        /** Called when a woven call by a thread that had done {@code before} made the future done, or {@code replaced} its result. */
        private synchronized void madeDone(HappensBefore.Stamp before, boolean replaced) {
            Answer known = answer;
            if (!replaced && known == null) {
                madeDoneAfter = HappensBefore.merged(madeDoneAfter, before);
                return;
            }
            // Read as done before this: what followed it keeps that answer, and a reader from here on gets the new one.
            Outcome again = new Outcome(false);
            again.future = future;
            again.madeDoneAfter = replaced || known == null ? before : HappensBefore.merged(known.stamp(), before);
            replacedBy = again;
        }

        /** {@return whether what the future waits for is known to be unfinished, so nothing of that made it done} */
        private boolean waits() {
            List<Outcome> waitedFor = follows;
            if (waitedFor.isEmpty()) {
                return false;
            }
            for (Outcome one : waitedFor) {
                if (one.isPending() != any) {
                    return !any;
                }
            }
            return any;
        }
    }

    /** What a run of a periodic task did, or whoever scheduled a task, and the pool it is one of. */
    private record LastRun(HappensBefore.Stamp ended, WeakReference<ExecutorService> pool) { }

    /** One of the works that may make a future done, and those handed over before it. */
    private record Work(Outcome outcome, @Nullable Work earlier) { }

    /**
     * What made one future done: everything its reader comes after, {@code null} when nothing is known.
     *
     * @param stamp   all that was read
     * @param settled what of it holds for good
     * @param open    whose part does not, and is to be asked again: a woven call that may have made that future done
     *                had begun and not returned, and what it publishes is taken back when it is refused
     */
    private record Answer(HappensBefore.@Nullable Stamp stamp, HappensBefore.@Nullable Stamp settled,
                          List<Outcome> open) {

        static final Answer NOTHING = new Answer(null, null, List.of());

        /** How many are kept to be asked again; with more, the one that follows them all is. */
        static final int MOST_OPEN = 8;
    }

    /** One outcome on the way to an answer: what is known of it by now, and which others are still to be asked. */
    private static final class Visit {

        private final Outcome outcome;

        /** Whether no later look can find more. Asked first: what is read after it is then complete. */
        private final boolean over;

        private final Iterator<Outcome> toAsk;

        /** As in {@link Answer}. One object while nothing is open. */
        private HappensBefore.@Nullable Stamp stamp;
        private HappensBefore.@Nullable Stamp settled;
        private List<Outcome> open = List.of();

        /** Whether no woven call that may have made this very future done was under way. */
        private final boolean stands;

        Visit(Outcome outcome) {
            this.outcome = outcome;
            Object future = outcome.future();
            // Asked before all else, and once more at the end.
            Completion[] calls = future == null ? null : UNDER_WAY.get(placeOf(future));
            this.over = outcome.isOver();
            List<Outcome> follows = List.of();
            HappensBefore.Stamp after = outcome.madeDoneAfter(future, calls);
            if (after != null) { // and its work may be running still
                hears(after);
                if (after != outcome.madeDoneAfter && future instanceof CompletableFuture) { // NOPMD CompareObjectsWithEquals - identity
                    // Read off a call still under way, which may be refused, since another gave the very same value.
                    hears(releasedByWhatMadeItDone(future));
                }
            } else {
                // What a woven complete or cancel released, on a future nothing was known of then.
                hears(future instanceof CompletableFuture ? releasedByWhatMadeItDone(future) : null);
                if (future == null || !(isCancelled(future) || failedByItself(future))) {
                    for (Work one = outcome.alsoBy; one != null; one = one.earlier()) {
                        hears(one.outcome().finished);
                    }
                    if (!outcome.waits()) {
                        hears(outcome.finished);
                        follows = outcome.follows;
                        if (outcome.any) {
                            follows = follows.stream().filter(one -> !one.isPending()).toList();
                        }
                    }
                }
            }
            Answer known = outcome.answer != null ? outcome.answer : outcome.soFar;
            if (known != null) { // and what it followed is gone, or about to be
                hears(known.settled());
                follows = known.open();
            }
            this.settled = stamp;
            this.stands = future == null || Completion.noneSince(calls, future);
            this.toAsk = follows.iterator();
        }

        private void hears(HappensBefore.@Nullable Stamp more) {
            stamp = HappensBefore.merged(stamp, more);
        }

        @SuppressWarnings("ReferenceEquality") // the very same stamps, so one is enough
        void heard(Answer answer) {
            boolean one = settled == stamp && answer.settled() == answer.stamp(); // NOPMD CompareObjectsWithEquals - identity
            hears(answer.stamp());
            settled = one ? stamp : HappensBefore.merged(settled, answer.settled());
            for (Outcome still : answer.open()) {
                if (!open.contains(still)) {
                    open = open.isEmpty() ? new ArrayList<>() : open;
                    open.add(still);
                }
            }
        }

        /**
         * {@return what was found} Once the future is done, that takes the place of what it followed, but for what is
         * open: a chain grown inside the {@code complete} of its first future is not walked to the start each time.
         */
        Answer end() {
            if (!stands || open.size() > Answer.MOST_OPEN) {
                return new Answer(stamp, null, List.of(outcome));
            }
            Answer answer = stamp == null && open.isEmpty() ? Answer.NOTHING : new Answer(stamp, settled, open);
            if (over) {
                if (open.isEmpty()) {
                    outcome.answer = answer;
                } else {
                    outcome.soFar = answer;
                }
                outcome.follows = List.of();
                outcome.alsoBy = null;
            }
            return answer;
        }
    }

    /**
     * {@return what made the done future of {@code first} done} A loop, each outcome once: a chain of futures is
     * as long as the program made it, and two of a pair may follow the same one (#2288).
     */
    private static Answer answerOf(Outcome first) {
        Answer known = first.answer;
        if (known != null) {
            return known;
        }
        Visit visit = new Visit(first);
        if (!visit.toAsk.hasNext()) { // most futures have a task or a function behind them
            return visit.end();
        }
        IdentityHashMap<Outcome, Answer> asked = new IdentityHashMap<>(); // NOPMD LooseCoupling - Error Prone wants an identity map called one
        Deque<Visit> path = new ArrayDeque<>();
        for (;;) {
            if (visit.toAsk.hasNext()) {
                Outcome next = visit.toAsk.next();
                // One on the path is marked too, should a future ever follow itself.
                Answer answer = next.answer != null ? next.answer : asked.putIfAbsent(next, Answer.NOTHING);
                if (answer != null) {
                    visit.heard(answer);
                } else {
                    path.push(visit);
                    visit = new Visit(next);
                }
            } else {
                Answer answer = visit.end();
                if (path.isEmpty()) {
                    return answer;
                }
                asked.put(visit.outcome, answer);
                visit = path.pop();
                visit.heard(answer);
            }
        }
    }

    /** {@return what this thread or the table knows of {@code future}, {@code null} for nothing} */
    private static @Nullable Outcome known(Object future) {
        return latest(future, Submissions.peek(future));
    }

    /**
     * {@return what goes by the work handed over for {@code future}, {@code null} when nothing is known of that} The thread
     * that runs a {@link AgentHandOffHooks.HandedTask} finds the same in it.
     */
    static @Nullable Object workBehind(Object future) {
        Handed mine = Submissions.peek(future);
        return mine != null ? mine.outcome : outcomeOf(future);
    }

    private static @Nullable Outcome latest(Object future, @Nullable Handed mine) {
        Outcome first = mine != null ? mine.outcome : outcomeOf(future);
        Outcome latest = first;
        while (latest != null && latest.replacedBy != null) {
            latest = latest.replacedBy;
        }
        if (first != null && first.replacedBy != null) {
            first.replacedBy = latest; // the ones between are not walked again
        }
        return latest;
    }

    /**
     * {@return how {@code future} comes to be done, as far as this thread or the table knows} One nothing is known
     * of is kept from here on, so a woven call that makes it done is known when the future itself is gone.
     */
    static Outcome of(Object future) {
        Outcome known = known(future);
        return known != null ? known : registered(future, new Outcome(false));
    }

    /** {@return {@code outcome}, kept for {@code future}, or what another thread kept for it first} */
    private static Outcome registered(Object future, Outcome outcome) {
        outcome.future = new WeakReference<>(future);
        int slot = slotOf(future);
        for (;;) {
            Outcome[] there = TABLE.get(slot);
            Outcome known = in(there, future);
            if (known != null) {
                return known;
            }
            if (TABLE.compareAndSet(slot, there, withFirst(outcome, future, there))) {
                return outcome;
            }
        }
    }

    /** {@return whether this thread or the table knows how {@code future} came to be done} */
    static boolean isKnown(Object future) {
        return known(future) != null;
    }

    /**
     * Called before {@code work} is handed over that makes {@code future} done unless something else does first
     * (#2290). What followed the future before hears the work too. A future done already is left as it is: the JDK
     * does not run the work.
     */
    @SuppressWarnings("ReferenceEquality") // this work's own outcome, not one like it
    static void mayBeDoneBy(Object future, Handed work) {
        if (isKnownDone(future)) {
            return;
        }
        Outcome known = known(future);
        Outcome kept = known != null ? known : registered(future, work.outcome);
        if (kept == work.outcome) { // NOPMD CompareObjectsWithEquals - identity
            Submissions.keep(future, work); // on this thread too, which forgets less
        } else {
            work.outcome.future = new WeakReference<>(future);
            kept.alsoBy(work.outcome);
        }
    }

    /**
     * {@return an outcome that is {@link #of} the {@code future} when that is done, and nothing until then} For one
     * that may be what a stage waits for: the stage is done before it when it is not.
     */
    static Outcome ofIfDone(Object future) {
        Outcome maybe = new Outcome(false); // never pending itself, so what follows it is not taken to wait
        maybe.follow(List.of(of(future)));
        return maybe;
    }

    /** {@return {@link #of} for each of {@code futures} there is} */
    static List<Outcome> of(@Nullable Object... futures) {
        List<Outcome> outcomes = new ArrayList<>(futures.length);
        for (Object future : futures) {
            if (future != null) {
                outcomes.add(of(future));
            }
        }
        return outcomes;
    }

    /**
     * Names what a call that made a future done released into it. The future itself stands for who put it into a collection,
     * and a thread that takes it out of one has not found it done (#2298).
     */
    private static final String DONE = "#done";

    /** {@return what a call that made {@code future} done released, {@code null} when no woven one did} */
    private static HappensBefore.@Nullable Stamp releasedByWhatMadeItDone(Object future) {
        return HappensBefore.hasReleased(future, DONE) ? HappensBefore.released(HappensBefore.fieldKey(future, DONE)) : null;
    }

    /** Takes what a call that made {@code future} done released, if a woven one did. */
    private static void acquireDone(Object future) {
        HappensBefore.receive(releasedByWhatMadeItDone(future));
    }

    /**
     * Orders the calling thread, which found {@code future} done, after what made it so.
     *
     * @param mine the work the calling thread remembers behind it, {@code null} when it remembers none
     */
    static void observed(Object future, @Nullable Handed mine) {
        Outcome outcome = latest(future, mine);
        if (outcome == null) {
            if (future instanceof CompletableFuture) {
                acquireDone(future); // what a woven complete released
            }
            return;
        }
        HappensBefore.receive(answerOf(outcome).stamp());
    }

    /**
     * Orders the calling thread, which found {@code future} cancelled, after what the thread that cancelled it did
     * before: a woven cancel released that (#2288). The work behind the future may be running still.
     *
     * <p>Only a scheduled task's future is cancelled by its pool, once that is shut down: a periodic one's by the thread of
     * the last run at its end, or by the one that shut it down, which found no run under way, and a delayed one's by that
     * thread if the pool's policy says so. So its reader comes after that run, and after the shutdown (#2290). A cancel in
     * unwoven code is not seen, and taken for the pool's once that is shut down as well.
     *
     * @param mine the work the calling thread remembers behind it, {@code null} when it remembers none
     */
    static void cancelObserved(Object future, @Nullable Handed mine) {
        acquireDone(future);
        Outcome outcome = latest(future, mine);
        LastRun last = outcome == null ? null : outcome.lastRun;
        if (outcome == null || last == null) {
            return;
        }
        // A cancel under way is asked for first: once it is not any more, it has said so. A pool told to go on with its
        // periodic tasks once shut down is not asked for that: it cancels them all the same when it is stopped.
        ExecutorService pool = last.pool().get();
        if (!Completion.isUnderWay(future) && CANCELLED_BY_HAND.get(future) == null && (pool == null || !EndedPools.isKnownOpen(pool))) {
            HappensBefore.receive(last.ended());
            if (pool != null) {
                EndedPools.foundCancelled(pool, future);
            }
        }
    }

    /**
     * The futures of scheduled tasks that a woven cancel made done, so that it is not taken for the pool's. Not in the
     * {@link #TABLE}, which forgets.
     */
    private static final WeakInstances<Boolean> CANCELLED_BY_HAND = new WeakInstances<>();

    /**
     * Orders the calling thread, which took {@code task} out of the queue of a pool, after its last run: a pool queues a
     * periodic task again when a run has ended.
     */
    static void takenOutOfItsQueue(Object task) {
        Outcome outcome = known(task);
        LastRun last = outcome == null ? null : outcome.lastRun;
        if (last != null) {
            HappensBefore.receive(last.ended());
        }
    }

    /** Orders the calling thread after what made each of {@code done} so. */
    static void observedAll(List<Outcome> done) {
        for (Outcome outcome : done) {
            HappensBefore.receive(answerOf(outcome).stamp());
        }
    }

    /**
     * A woven call that may make a future done: a {@code complete}, a {@code cancel} or an {@code obtrude}. What the
     * calling thread did before is published while the call runs, since another thread, or a function that runs
     * inside the call, may find the future done before it returns; and for good when the call made it done.
     */
    static final class Completion {

        /** The call came after the future was done, and publishes nothing. */
        private static final Completion TOO_LATE = new Completion(null, null, false);

        private final @Nullable Object future;
        private final @Nullable Object value;
        private final boolean replaces;

        /** What the calling thread did before the call. */
        private final HappensBefore.Stamp before = HappensBefore.handOff();

        private final HappensBefore.@Nullable Withdrawable release;

        /** Whether the call is a {@code cancel}. */
        private boolean cancels;

        /** Watches the dependents the call runs under a lock of its thread; {@code null} when it holds none. */
        private CompletableFutureCompleteUnderLockDetector.@Nullable Completing underLock;

        /** The same for the threads that the call interrupts. */
        private List<HappensBefore.Withdrawable> interrupts = List.of();

        private Completion(@Nullable Object future, @Nullable Object value, boolean replaces) {
            this.future = future;
            this.value = value;
            this.replaces = replaces;
            if (future == null) {
                this.release = null;
                return;
            }
            begins(this, placeOf(future));
            try {
                this.release = HappensBefore.releaseWithdrawable(HappensBefore.fieldKey(future, DONE));
            } catch (Throwable failed) { // NOPMD AvoidCatchingThrowable - a stack overflow, say: nobody will call returned
                ends(this, placeOf(future));
                throw failed;
            }
        }

        /**
         * {@return whether no call on {@code future} was under way at any time since {@code calls} were those at its
         * place} Answers no as well when a call on another future that shares the place began or returned meanwhile.
         */
        @SuppressWarnings("ReferenceEquality") // the very array
        private static boolean noneSince(Completion @Nullable [] calls, Object future) {
            if (UNDER_WAY.get(placeOf(future)) != calls) { // NOPMD CompareObjectsWithEquals - replaced by every call
                return false;
            }
            return !isAmong(calls, future);
        }

        /** {@return whether a woven call on {@code future} has begun and not returned} */
        private static boolean isUnderWay(Object future) {
            return isAmong(UNDER_WAY.get(placeOf(future)), future);
        }

        @SuppressWarnings("ReferenceEquality") // this very future
        private static boolean isAmong(Completion @Nullable [] calls, Object future) {
            if (calls != null) {
                for (Completion call : calls) {
                    if (call.future == future) { // NOPMD CompareObjectsWithEquals - identity
                        return true;
                    }
                }
            }
            return false;
        }

        /**
         * Called before a {@code complete} of {@code future}. Pair with {@link #returned}.
         *
         * @param value what the call would make it done with, {@code null} when that is no value
         */
        static Completion of(Object future, @Nullable Object value) {
            return isKnownDone(future) ? TOO_LATE : new Completion(future, value, false);
        }

        /**
         * Called before a {@code cancel} of {@code future}. Pair with {@link #returned}.
         *
         * @param interrupting whether the call is to interrupt the thread that runs the task
         */
        static Completion cancelling(Future<?> future, boolean interrupting) {
            Completion call = of(future, null);
            if (call.future == null) {
                return call;
            }
            call.cancels = true;
            if (interrupting) {
                try {
                    call.interrupts = Interrupts.comingToTheTaskOf(future);
                } catch (Throwable failed) { // NOPMD AvoidCatchingThrowable - as in the constructor
                    call.returned(false);
                    throw failed;
                }
            }
            return call;
        }

        /** Called before an {@code obtrude}, which may replace the result of a {@code future} others followed. */
        static Completion replacing(Object future) {
            Outcome outcome = known(future);
            if (outcome != null && isKnownDone(future)) {
                answerOf(outcome); // while it can be read
            }
            return new Completion(future, null, true);
        }

        /**
         * {@return this call, the dependents it is about to run on this thread watched if the thread holds a lock}
         * Outside any lock this costs one field read (#2327).
         *
         * @param operation the call, for the report
         */
        Completion watching(String operation) {
            if (future instanceof CompletableFuture && HeldLocks.anyHeld()) {
                underLock = AgentHandOffHooks.completingUnderLock(operation);
            }
            return this;
        }

        /** Called once the call returned or threw. */
        void returned(boolean saysItDid) {
            if (underLock != null) {
                underLock.end();
            }
            if (future == null) {
                return;
            }
            try {
                // A cancel of the task's own class may do it and say no. What says that it did is the JDK's part of the task.
                boolean madeItDone = saysItDid || (cancels && stateOf(future) == Future.State.CANCELLED
                        && !isTheJdks(future.getClass(), "cancel", boolean.class));
                Outcome outcome = known(future);
                if (madeItDone && future instanceof ScheduledFuture) {
                    CANCELLED_BY_HAND.put(future, true);
                }
                if (madeItDone && outcome != null) {
                    outcome.madeDone(before, replaces);
                } else if (!madeItDone) {
                    HappensBefore.withdraw(release);
                    interrupts.forEach(HappensBefore::withdraw); // it came too late, and interrupted nobody
                }
            } finally {
                ends(this, placeOf(future));
            }
        }

        /**
         * {@return whether {@code done} holds the very value of this call, which its work would hardly return} That
         * is not said of a value many hold: the work may have made it done with the same one just before.
         */
        @SuppressWarnings("ReferenceEquality") // the very object given
        private boolean gaveItsValueTo(Object done) {
            if (value == null || value instanceof Boolean || value instanceof Number || value instanceof Character
                    || value instanceof Enum || done.getClass() != CompletableFuture.class) {
                return false;
            }
            Future<?> asked = (Future<?>) done;
            return asked.state() == Future.State.SUCCESS
                    && asked.resultNow() == value; // NOPMD CompareObjectsWithEquals - identity
        }
    }

    /**
     * {@return whether the done {@code future} failed with an exception somebody gave it} The JDK wraps what a
     * task, a stage function or a future waited for threw in a {@code CompletionException}; a timeout and a
     * {@code completeExceptionally} give theirs as it is (#2288). Asked of the JDK's own class alone.
     */
    private static boolean failedByItself(Object future) {
        if (future.getClass() != CompletableFuture.class) {
            return false;
        }
        CompletableFuture<?> asked = (CompletableFuture<?>) future;
        return asked.isCompletedExceptionally()
                && asked.handle((value, failure) -> !(failure instanceof CompletionException)).join();
    }

    /**
     * What of a future's class says how it stands without running code of the user's. The code under test did
     * not ask what the agent asks here, so an answer of the user's is left alone: it may ask itself through a
     * hook, wait, throw, or read what another task wrote.
     */
    private enum Asked {
        /** Its {@code isDone} and {@code isCancelled}, which are the JDK's. */
        ANSWERS,
        /** Its {@code state}, which is: a subclass of a {@code FutureTask} say that answers for itself. */
        STATE,
        /** As {@link #STATE}, but its {@code get} is its own too, and may wait for more than the JDK's part of it. */
        STATE_AND_OWN_GET,
        NOTHING
    }

    private static final ClassValue<Asked> ASKED = new ClassValue<>() {
        @Override
        protected Asked computeValue(Class<?> type) {
            try {
                if (isOfTheJdk(type, "isDone") && isOfTheJdk(type, "isCancelled")) {
                    return Asked.ANSWERS;
                }
                if (!isOfTheJdk(type, "state") || type.getMethod("state").isDefault()) {
                    return Asked.NOTHING; // the one of the interface asks the class again
                }
                return isOfTheJdk(type, "get") ? Asked.STATE : Asked.STATE_AND_OWN_GET;
            } catch (NoSuchMethodException | LinkageError | SecurityException unknown) {
                return Asked.NOTHING;
            }
        }
    };

    /**
     * {@return how {@code future} stands, asked of the JDK's own code alone, {@code null} when that does not say} One that
     * is done without being cancelled is {@code SUCCESS} here, whether it failed or not.
     */
    private static Future.@Nullable State stateOf(Object future) {
        if (!(future instanceof Future<?> asked)) {
            return null;
        }
        try {
            return switch (ASKED.get(future.getClass())) {
                case ANSWERS -> !asked.isDone() ? Future.State.RUNNING
                        : asked.isCancelled() ? Future.State.CANCELLED : Future.State.SUCCESS;
                case STATE, STATE_AND_OWN_GET -> {
                    Future.State state = asked.state();
                    yield state == Future.State.FAILED ? Future.State.SUCCESS : state;
                }
                case NOTHING -> null;
            };
        } catch (RuntimeException refused) { // NOPMD AvoidCatchingGenericException - a minimal stage does not say
            return null;
        }
    }

    /** {@return whether {@code future} is done, asked of the JDK's own code alone} */
    static boolean isKnownDone(Object future) {
        Future.State state = stateOf(future);
        return state != null && state != Future.State.RUNNING;
    }

    /** {@return whether a wait for {@code future} is known to return at once, asked of the JDK's own code alone} */
    static boolean isKnownToWaitNoMore(Object future) {
        return isKnownDone(future) && ASKED.get(future.getClass()) != Asked.STATE_AND_OWN_GET;
    }

    /** {@return whether {@code future} is not done, asked of the JDK's own code alone} */
    static boolean isKnownUndone(Object future) {
        return stateOf(future) == Future.State.RUNNING;
    }

    private static final Class<?> MINIMAL_STAGE = CompletableFuture.completedStage(null).getClass();

    /** {@return whether {@code future} is a stage of the JDK's that refuses to say it is done, and is} Its copy says. */
    private static boolean isDoneMinimalStage(Object future) {
        return future.getClass() == MINIMAL_STAGE && ((CompletableFuture<?>) future).toCompletableFuture().isDone();
    }

    private static boolean isOfTheJdk(Class<?> type, String method, Class<?>... takes) throws NoSuchMethodException {
        Class<?> declaring = type.getMethod(method, takes).getDeclaringClass();
        return declaring.getClassLoader() == null && !Proxy.isProxyClass(declaring); // a proxy may have the JDK's loader
    }

    /** {@return whether {@code type} has this method and leaves it to the JDK} */
    static boolean isTheJdks(Class<?> type, String method, Class<?>... takes) {
        try {
            return isOfTheJdk(type, method, takes);
        } catch (NoSuchMethodException | LinkageError | SecurityException unknown) {
            return false;
        }
    }

    /** Whether a class of stage leaves {@code toCompletableFuture} to the JDK. */
    private static final ClassValue<Boolean> CONVERTED_BY_THE_JDK = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return isTheJdks(type, "toCompletableFuture");
        }
    };

    /** Which waits for its end a class of future leaves to the JDK. */
    private record JdksWaits(boolean join, boolean get, boolean timedGet) { }

    private static final ClassValue<JdksWaits> WAITS = new ClassValue<>() {
        @Override
        protected JdksWaits computeValue(Class<?> type) {
            return new JdksWaits(isTheJdks(type, "join"), isTheJdks(type, "get"),
                    isTheJdks(type, "get", long.class, TimeUnit.class));
        }
    };

    /** {@return whether {@code future.join()} is the JDK's own, which runs none of the program's code itself but others' tasks} */
    static boolean joinsInTheJdk(Object future) {
        return WAITS.get(future.getClass()).join();
    }

    /** As {@link #joinsInTheJdk}, for {@code get()}. */
    static boolean getsInTheJdk(Object future) {
        return WAITS.get(future.getClass()).get();
    }

    /** As {@link #joinsInTheJdk}, for {@code get(long, TimeUnit)}. */
    static boolean getsInTimeInTheJdk(Object future) {
        return WAITS.get(future.getClass()).timedGet();
    }

    /**
     * {@return whether a stage whose function returned {@code result} waits for that very object} The JDK asks it
     * for its {@code toCompletableFuture}, and one that answers for itself may name another.
     */
    static boolean isWaitedForItself(@Nullable Object result) {
        return result instanceof CompletableFuture && CONVERTED_BY_THE_JDK.get(result.getClass());
    }

    /** The futures of classes that answer for themselves which the calling thread is asking, one inside the other. */
    private static final ThreadLocal<@Nullable List<Object>> ASKING = new ThreadLocal<>();

    /** How many may ask each other: a class whose answer makes a new one, and asks that, would never end. */
    private static final int ASKED_AT_ONCE = 16;

    /**
     * {@return whether {@code future} says it is done} One that throws instead does not say so: a minimal stage,
     * {@code completedStage} and what is derived from one, refuses the question. Nor does one that is no future of the
     * JDK's and is being asked already: a class may answer with a {@code get} of its own.
     *
     * <p>That runs code of the user's which the program did not run here, so ask once and keep the answer.
     */
    static boolean isDone(Object future) {
        return isKnownToWaitNoMore(future)
                || (!isKnownUndone(future) && future instanceof Future<?> asked && saysItIsDone(asked));
    }

    @SuppressWarnings("ReferenceEquality") // the very future
    private static boolean saysItIsDone(Future<?> future) {
        List<Object> outer = ASKING.get();
        List<Object> asking = outer == null ? new ArrayList<>(2) : outer;
        if (asking.size() == ASKED_AT_ONCE || asking.stream().anyMatch(asked -> asked == future)) { // NOPMD CompareObjectsWithEquals - identity
            return false;
        }
        asking.add(future);
        if (outer == null) {
            ASKING.set(asking);
        }
        try {
            return future.isDone();
        } catch (Throwable refused) { // NOPMD AvoidCatchingThrowable - the program did not ask, and goes on
            return false;
        } finally {
            asking.removeLast();
            if (outer == null) {
                ASKING.remove();
            }
        }
    }

    /**
     * {@return whether {@code future} was cancelled, which its work did not do and may not know of yet} No for
     * a class that answers for itself, whose reader is then ordered after the work as if it had finished.
     */
    static boolean isCancelled(Object future) {
        return stateOf(future) == Future.State.CANCELLED;
    }
}
