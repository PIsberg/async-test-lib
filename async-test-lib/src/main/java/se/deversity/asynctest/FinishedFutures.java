package se.deversity.asynctest;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReferenceArray;

import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.AgentHandOffHooks.Handed;
import se.deversity.asynctest.AgentHandOffHooks.Submissions;
import se.deversity.asynctest.diagnostics.HappensBefore;

/**
 * How the work behind a future finished, for whichever thread finds the future done (#2278). The thread that
 * handed the work over remembers its own futures ({@link Submissions}); any other finds them here.
 *
 * <p>Each future is in the one slot its identity hash names: a table of a fixed size, so a submission costs
 * two small objects and no map entry. A later future in the same slot replaces the earlier one, whose get on
 * another thread then orders nothing. A slot is read only for the very future in it, so two that share a hash
 * are never taken for one another.
 */
final class FinishedFutures {

    private static final AtomicReferenceArray<Outcome> TABLE = new AtomicReferenceArray<>(4096);

    private FinishedFutures() { }

    private static int slotOf(Object future) {
        return System.identityHashCode(future) & (TABLE.length() - 1);
    }

    /** Keeps {@code outcome} for whoever finds {@code future} done. */
    static void remember(Object future, Outcome outcome) {
        outcome.future = new WeakReference<>(future);
        TABLE.set(slotOf(future), outcome);
    }

    private static @Nullable Outcome outcomeOf(Object future) {
        Outcome outcome = TABLE.get(slotOf(future));
        return outcome != null && outcome.isOf(future) ? outcome : null;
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

        /** Set when a woven call made the future done rather than what it waits for (#2288). */
        private volatile boolean elsewhere;

        private volatile List<Outcome> follows = List.of();

        /** What a thread that found the future done made of all this, for good; set before {@link #follows} is dropped. */
        private volatile @Nullable Answer answer;

        /**
         * What holds for the future since a woven {@code obtrude} on it, done already, replaced its result. What
         * followed it keeps this outcome.
         */
        private volatile @Nullable Outcome replacedBy;

        /** Whether one of {@link #follows} is enough, as for an {@code anyOf}. */
        private final boolean any;

        Outcome(boolean any) {
            this.any = any;
        }

        /** Says what the future waits for from here on. */
        void follow(List<Outcome> next) {
            follows = next;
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
            if (known != null && ANSWERED_BY_THE_JDK.get(known.getClass()) && isDone(known)) {
                return false;
            }
            finished = stamp;
            return true;
        }

        private @Nullable Object future() {
            WeakReference<Object> known = future;
            return known == null ? null : known.get();
        }

        private boolean isOf(Object asked) {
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
            return still == null || (ANSWERED_BY_THE_JDK.get(still.getClass()) && isDone(still));
        }

        /** {@return whether the future is known not to be done yet} */
        private boolean isPending() {
            if (answer != null) {
                return false;
            }
            Object known = future();
            if (known instanceof Future<?> asked && ANSWERED_BY_THE_JDK.get(known.getClass())) {
                try {
                    return !asked.isDone();
                } catch (RuntimeException refused) { // NOPMD AvoidCatchingGenericException - a minimal stage does not say
                    return false;
                }
            }
            return false;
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

    /** What made one future done: everything its reader comes after, {@code null} when nothing is known. */
    private record Answer(HappensBefore.@Nullable Stamp stamp) {
        static final Answer NOTHING = new Answer(null);
    }

    /** One outcome on the way to an answer: what is known of it by now, and which others are still to be asked. */
    private static final class Visit {

        private final Outcome outcome;

        /** Whether no later look can find more. Asked first: what is read after it is then complete. */
        private final boolean over;

        private final Iterator<Outcome> toAsk;

        private HappensBefore.@Nullable Stamp stamp;

        Visit(Outcome outcome) {
            this.outcome = outcome;
            this.over = outcome.isOver();
            Object future = outcome.future();
            // What a woven complete or cancel released.
            this.stamp = future instanceof CompletableFuture ? HappensBefore.released(future) : null;
            List<Outcome> follows = List.of();
            if (!outcome.elsewhere && !outcome.waits()
                    && (future == null || !(isCancelled(future) || failedByItself(future)))) {
                heard(outcome.finished);
                follows = outcome.follows;
                if (outcome.any) {
                    follows = follows.stream().filter(one -> !one.isPending()).toList();
                }
            } // else its work may be running still
            Answer settledMeanwhile = outcome.answer;
            if (settledMeanwhile != null) { // and what it followed is gone
                heard(settledMeanwhile.stamp());
                follows = List.of();
            }
            this.toAsk = follows.iterator();
        }

        void heard(HappensBefore.@Nullable Stamp more) {
            stamp = HappensBefore.merged(stamp, more);
        }

        Answer end() {
            Answer answer = stamp == null ? Answer.NOTHING : new Answer(stamp);
            if (over) {
                outcome.answer = answer;
                outcome.follows = List.of();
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
        IdentityHashMap<Outcome, Answer> asked = new IdentityHashMap<>();
        Deque<Visit> path = new ArrayDeque<>();
        for (;;) {
            if (visit.toAsk.hasNext()) {
                Outcome next = visit.toAsk.next();
                // One on the path is marked too, should a future ever follow itself.
                Answer answer = next.answer != null ? next.answer : asked.putIfAbsent(next, Answer.NOTHING);
                if (answer != null) {
                    visit.heard(answer.stamp());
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
                visit.heard(answer.stamp());
            }
        }
    }

    /** {@return what this thread or the table knows of {@code future}, {@code null} for nothing} */
    private static @Nullable Outcome known(Object future) {
        return latest(future, Submissions.peek(future));
    }

    private static @Nullable Outcome latest(Object future, @Nullable Handed mine) {
        Outcome latest = mine != null ? mine.outcome : outcomeOf(future);
        while (latest != null && latest.replacedBy != null) {
            latest = latest.replacedBy;
        }
        return latest;
    }

    /** {@return how {@code future} comes to be done, as far as this thread or the table knows} */
    static Outcome of(Object future) {
        Outcome known = known(future);
        if (known != null) {
            return known;
        }
        Outcome unknown = new Outcome(false);
        unknown.future = new WeakReference<>(future);
        return unknown;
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
     * Orders the calling thread, which found {@code future} done, after what made it so.
     *
     * @param mine the work the calling thread remembers behind it, {@code null} when it remembers none
     */
    static void observed(Object future, @Nullable Handed mine) {
        Outcome outcome = latest(future, mine);
        if (outcome == null) {
            if (future instanceof CompletableFuture) {
                HappensBefore.acquire(future); // what a woven complete released
            }
            return;
        }
        HappensBefore.receive(answerOf(outcome).stamp());
    }

    /** Orders the calling thread after what made each of {@code done} so. */
    static void observedAll(List<Outcome> done) {
        for (Outcome outcome : done) {
            HappensBefore.receive(answerOf(outcome).stamp());
        }
    }

    /** Called when a woven call made {@code future} done, after it released: what the future waits for did not. */
    static void madeDone(Object future) {
        Outcome outcome = known(future);
        if (outcome == null) {
            return;
        }
        if (outcome.answer == null) {
            outcome.elsewhere = true;
            return;
        }
        // Read as done before this: what followed it keeps that answer, and a reader from here on gets the new one.
        Outcome again = new Outcome(false);
        again.future = outcome.future;
        again.elsewhere = true;
        outcome.replacedBy = again;
    }

    /** Called before a woven {@code obtrude}, which may replace the result of a {@code future} others followed. */
    static void aboutToBeReplaced(Object future) {
        Outcome outcome = known(future);
        if (outcome != null && isDone(future)) {
            answerOf(outcome);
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
     * Whether the JDK's own {@code isDone} and {@code isCancelled} answer for a class. The code under test did
     * not ask what the agent asks here, so an answer of the user's is left alone: it may ask itself through a
     * hook, wait, throw, or read what another task wrote.
     */
    private static final ClassValue<Boolean> ANSWERED_BY_THE_JDK = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return isOfTheJdk(type, "isDone") && isOfTheJdk(type, "isCancelled");
            } catch (NoSuchMethodException | LinkageError | SecurityException unknown) {
                return false;
            }
        }
    };

    private static boolean isOfTheJdk(Class<?> type, String method) throws NoSuchMethodException {
        return type.getMethod(method).getDeclaringClass().getClassLoader() == null;
    }

    /** Whether a class of stage leaves {@code toCompletableFuture} to the JDK. */
    private static final ClassValue<Boolean> CONVERTED_BY_THE_JDK = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return isOfTheJdk(type, "toCompletableFuture");
            } catch (NoSuchMethodException | LinkageError | SecurityException unknown) {
                return false;
            }
        }
    };

    /**
     * {@return whether a stage whose function returned {@code result} waits for that very object} The JDK asks it
     * for its {@code toCompletableFuture}, and one that answers for itself may name another.
     */
    static boolean isWaitedForItself(@Nullable Object result) {
        return result instanceof CompletableFuture && CONVERTED_BY_THE_JDK.get(result.getClass());
    }

    /**
     * {@return whether {@code future} says it is done} One that throws a {@code RuntimeException} instead does
     * not say so: a minimal stage, {@code completedStage} and what is derived from one, refuses the question.
     */
    static boolean isDone(Object future) {
        try {
            return future instanceof Future<?> asked && asked.isDone();
        } catch (RuntimeException refused) { // NOPMD AvoidCatchingGenericException - the user's code goes on
            return false;
        }
    }

    /**
     * {@return whether {@code future} was cancelled, which its work did not do and may not know of yet} No for
     * a class that answers for itself, whose reader is then ordered after the work as if it had finished.
     */
    static boolean isCancelled(Object future) {
        try {
            return ANSWERED_BY_THE_JDK.get(future.getClass())
                    && future instanceof Future<?> asked && asked.isCancelled();
        } catch (RuntimeException refused) { // NOPMD AvoidCatchingGenericException - the user's code goes on
            return false;
        }
    }
}
