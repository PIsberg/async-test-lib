package se.deversity.asynctest;

import java.lang.ref.WeakReference;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Predicate;

import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.diagnostics.HappensBefore;

/**
 * How the work behind a future finished, for a thread that did not hand the work over (#2278); the one that
 * did remembers its own futures ({@link AgentHandOffHooks.Submissions}).
 *
 * <p>Each future is in the one slot its identity hash names: a table of a fixed size, so a submission costs
 * one small object and no map entry. A later future in the same slot replaces the earlier one, whose get on
 * another thread then orders nothing. A slot is read only for the very future in it, so two that share a hash
 * are never taken for one another.
 */
final class FinishedFutures {

    private static final AtomicReferenceArray<Outcome> TABLE = new AtomicReferenceArray<>(4096);

    private FinishedFutures() { }

    private static int slotOf(Object future) {
        return System.identityHashCode(future) & (TABLE.length() - 1);
    }

    static void remember(Object future, Outcome outcome) {
        TABLE.set(slotOf(future), outcome);
    }

    /**
     * {@return the stamp the work behind {@code future} finished with, whichever thread handed it over,
     * or {@code null} when it has not finished or is not known}
     */
    static HappensBefore.@Nullable Stamp stampOf(Object future) {
        Outcome outcome = TABLE.get(slotOf(future));
        return outcome != null && outcome.refersTo(future) ? outcome.finished : null;
    }

    /**
     * How the work behind one future finished, for a thread other than the one that handed it over
     * (#2278). Holds neither the work nor, strongly, the future, so it keeps nothing of the user's.
     */
    static final class Outcome extends WeakReference<Object> {

        volatile HappensBefore.@Nullable Stamp finished;

        Outcome(Object future) {
            super(future);
        }

        boolean isDone() {
            return FinishedFutures.isDone(get());
        }
    }

    /** Set while this thread asks a future of the user's, whose answer may run woven code. */
    private static final ThreadLocal<@Nullable Boolean> ASKING = new ThreadLocal<>();

    /** {@return whether {@code future} says it is done} */
    static boolean isDone(@Nullable Object future) {
        return says(future, Future::isDone);
    }

    /** {@return whether {@code future} says it was cancelled, which its work did not do and may not know of yet} */
    static boolean isCancelled(@Nullable Object future) {
        return says(future, Future::isCancelled);
    }

    /**
     * {@return whether this thread is asking a future on the agent's behalf} What the answer looks at, the
     * code under test did not, so it orders nothing.
     */
    static boolean asking() {
        return ASKING.get() != null;
    }

    /**
     * Asks a future of the user's. A minimal stage, {@code completedStage} and what is derived from one, is a
     * {@code Future} that refuses both questions: that says no. A class of the user's may answer by asking
     * itself through a hook, which would ask again without end, so it is not asked while it answers.
     */
    private static boolean says(@Nullable Object future, Predicate<Future<?>> question) {
        if (!(future instanceof Future<?> asked)) {
            return false;
        }
        boolean usersOwn = asked.getClass().getClassLoader() != null; // the JDK's own run no hook
        if (usersOwn) {
            if (asking()) {
                return false;
            }
            ASKING.set(Boolean.TRUE);
        }
        try {
            return question.test(asked);
        } catch (RuntimeException refused) { // NOPMD AvoidCatchingGenericException - the user's code goes on
            return false;
        } finally {
            if (usersOwn) {
                ASKING.remove();
            }
        }
    }
}
