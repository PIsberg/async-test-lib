package se.deversity.asynctest;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReferenceArray;

import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.AgentHandOffHooks.Handed;
import se.deversity.asynctest.AgentHandOffHooks.HandedTask;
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
     * stage whose function returned another or was never called, is the outcomes it {@link #follows}.
     */
    static final class Outcome {

        /** The future, once there is one: a stage function can end before the call that registered it returns. */
        private volatile @Nullable WeakReference<Object> future;

        private volatile HappensBefore.@Nullable Stamp finished;

        /** Set when a woven call made the future done, or a timeout did, rather than what it waits for (#2288). */
        private volatile boolean elsewhere;

        private volatile List<Outcome> follows = List.of();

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

        /** {@return whether the future is known not to be done yet} */
        private boolean isPending() {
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

    /** {@return how {@code future} comes to be done, as far as this thread or the table knows} */
    static Outcome of(Object future) {
        Handed mine = Submissions.peek(future);
        Outcome known = mine != null ? mine.outcome : outcomeOf(future);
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
        Outcome outcome = mine != null ? mine.outcome : outcomeOf(future);
        if (outcome == null) {
            if (future instanceof CompletableFuture) {
                HappensBefore.acquire(future); // what a woven complete released
            }
            return;
        }
        observedAll(after(outcome));
    }

    /**
     * Orders the calling thread after each of {@code first} and what those follow. A loop, each outcome once: a
     * chain of futures is as long as the program made it, and two of a pair may follow the same one (#2288).
     */
    static void observedAll(List<Outcome> first) {
        List<Outcome> next = first;
        for (int link = 0; link < 8 && next.size() == 1; link++) { // most chains end here, and need no set
            next = after(next.get(0));
        }
        if (next.isEmpty()) {
            return;
        }
        Deque<Outcome> toFollow = new ArrayDeque<>(next);
        Set<Outcome> followed = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Outcome outcome = toFollow.poll(); outcome != null; outcome = toFollow.poll()) {
            if (followed.add(outcome)) {
                toFollow.addAll(after(outcome));
            }
        }
    }

    /** Orders the calling thread after what is known of one done future, {@return what that one follows in turn} */
    private static List<Outcome> after(Outcome outcome) {
        Object future = outcome.future();
        if (future instanceof CompletableFuture) {
            HappensBefore.acquire(future); // what a woven complete or cancel released
        }
        if (outcome.elsewhere || outcome.waits()
                || (future != null && (isCancelled(future) || failedByItself(future)))) {
            return List.of(); // its work may be running still
        }
        HappensBefore.receive(outcome.finished);
        List<Outcome> follows = outcome.follows;
        return outcome.any ? follows.stream().filter(one -> !one.isPending()).toList() : follows;
    }

    /** Called when a woven call made {@code future} done, after it released: what the future waits for did not. */
    static void madeDone(Object future) {
        Outcome outcome = outcomeOf(future);
        if (outcome != null) {
            outcome.elsewhere = true;
        }
    }

    /**
     * Called before a {@code completeOnTimeout} on {@code future}, whose value cannot be told from its work's own:
     * looks, once it is done, whether what it waits for is.
     */
    static void timeoutMayComplete(CompletableFuture<Object> future) {
        Handed mine = Submissions.peek(future);
        if (mine != null && !(mine instanceof HandedTask) && future.getClass() == CompletableFuture.class
                && !future.isDone()) {
            Outcome outcome = mine.outcome;
            future.whenComplete((value, failure) -> {
                if (failure == null && outcome.waits()) {
                    outcome.elsewhere = true;
                }
            });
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
                return type.getMethod("isDone").getDeclaringClass().getClassLoader() == null
                        && type.getMethod("isCancelled").getDeclaringClass().getClassLoader() == null;
            } catch (NoSuchMethodException | LinkageError | SecurityException unknown) {
                return false;
            }
        }
    };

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
