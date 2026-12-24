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

        /** {@return whether the future is known to be done already} */
        boolean isDone() {
            Object future = get();
            return future != null && ANSWERED_BY_THE_JDK.get(future.getClass()) && FinishedFutures.isDone(future);
        }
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
        return says(future, Future::isDone);
    }

    /**
     * {@return whether {@code future} was cancelled, which its work did not do and may not know of yet} No for
     * a class that answers for itself, whose reader is then ordered after the work as if it had finished.
     */
    static boolean isCancelled(Object future) {
        return ANSWERED_BY_THE_JDK.get(future.getClass()) && says(future, Future::isCancelled);
    }

    private static boolean says(Object future, Predicate<Future<?>> question) {
        try {
            return future instanceof Future<?> asked && question.test(asked);
        } catch (RuntimeException refused) { // NOPMD AvoidCatchingGenericException - the user's code goes on
            return false;
        }
    }
}
