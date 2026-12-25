package se.deversity.asynctest;

import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.AgentHandOffHooks.HandedTask;
import se.deversity.asynctest.FinishedFutures.Outcome;

/**
 * The tasks of one woven {@code invokeAll} or {@code invokeAny}, each run as a {@link HandedTask}, so a race in one
 * counts for the run that made the call (#2290). The call waits inside the JDK, and what it waited for is known only
 * when it is back: every task that was not cancelled for the one, for the other the task whose value it returned.
 */
final class HandedBatch {

    /** One task, with what became of it. */
    private static final class Member implements Callable<Object> {

        private final HandedTask handed;

        /** How many of the batch have ended. All that a task still running when the call returned keeps of the others. */
        private final AtomicInteger ended;
        private volatile @Nullable Object value;
        private volatile boolean failed;

        /** The task's place among those that ended, 0 until it has. Set last. */
        private volatile int place;

        Member(HandedTask handed, AtomicInteger ended) {
            this.handed = handed;
            this.ended = ended;
        }

        @Override
        public @Nullable Object call() throws Exception {
            try {
                Object returned = handed.call();
                value = returned;
                return returned;
            } catch (Throwable thrown) { // NOPMD AvoidCatchingThrowable - noted and rethrown as is
                failed = true;
                throw thrown;
            } finally {
                place = ended.incrementAndGet();
            }
        }

        /** The task's own, so a future that prints its task prints the caller's. */
        @Override
        public String toString() {
            return handed.toString();
        }
    }

    private final AtomicInteger ended = new AtomicInteger();

    private final ExecutorService executor;
    private final Collection<? extends @Nullable Callable<Object>> given;

    /**
     * One for each task the executor asked for, {@code null} for a {@code null} one, which is the executor's to
     * refuse. Used by the calling thread alone.
     */
    private final List<@Nullable Member> members = new ArrayList<>();

    /**
     * What the calling thread worked for, set aside while it waits, {@code null} when it does not or works for nobody. A thread
     * of a fork/join pool runs other tasks meanwhile, as in a {@code join}, and those that are the run's say so themselves.
     */
    private @Nullable Object aside;

    private HandedBatch(ExecutorService executor, Collection<? extends @Nullable Callable<Object>> given) {
        this.executor = executor;
        this.given = given;
    }

    /**
     * {@return the batch to call {@code executor} with in place of {@code tasks}, or {@code null} when it might hand
     * one of them to code that would see it is not the caller's}
     */
    static @Nullable HandedBatch of(ExecutorService executor,
                                    @Nullable Collection<? extends @Nullable Callable<Object>> tasks) {
        return tasks == null || !AgentConcurrencyUtilHooks.runsInvisibly(executor) ? null
                : new HandedBatch(executor, tasks);
    }

    /**
     * {@return the tasks to hand the executor, in the order given} Each is read when the executor asks for it: a
     * collection may make its tasks as they are read, and one of them only once an earlier one ran. A task comes
     * after what the thread had done when it read it. A timed {@code invokeAll} reads them all before it executes the
     * first, so what reading a later one did is before an earlier one too, and not counted.
     */
    Collection<Callable<Object>> tasks() {
        return new AbstractCollection<>() {
            @Override
            public Iterator<Callable<Object>> iterator() {
                Iterator<? extends @Nullable Callable<Object>> asked = given.iterator();
                members.clear();
                return new Iterator<>() {
                    @Override
                    public boolean hasNext() {
                        boolean more = asked.hasNext();
                        if (!more && aside == null) { // all are handed over, for the caller, and it waits for them now
                            aside = AgentForkJoinHooks.waitStarting(!(executor instanceof ForkJoinPool));
                        }
                        return more;
                    }

                    @Override
                    @SuppressWarnings("NullAway") // a null task is passed on for the executor to refuse
                    public Callable<Object> next() {
                        Callable<Object> task = asked.next();
                        Member member = task == null ? null
                                : new Member(HandedTask.outsideTheRound(task).onExecutor(executor).once(), ended);
                        members.add(member);
                        return member;
                    }
                };
            }

            @Override
            public int size() {
                return given.size();
            }

            @Override
            public boolean isEmpty() {
                return given.isEmpty();
            }
        };
    }

    /** Called when the call has returned or thrown: the calling thread goes on with what it did before. */
    static void waitEnded(@Nullable HandedBatch batch) {
        if (batch != null) {
            AgentForkJoinHooks.waitEnded(batch.aside);
            batch.aside = null;
        }
    }

    /** {@return how many tasks the executor has read} The collection is not asked: its size may cost, or have changed. */
    int read() {
        return members.size();
    }

    /** Orders the calling thread, whose {@code invokeAll} returned {@code futures}, after each task not cancelled. */
    void allDone(List<Future<Object>> futures) {
        for (int i = 0; i < futures.size(); i++) { // as many as there were tasks, and in their order
            Member member = members.get(i);
            if (member != null) {
                Future<Object> future = futures.get(i);
                FinishedFutures.remember(future, member.handed.outcome);
                AgentConcurrencyUtilHooks.observed(future, member.handed);
            }
        }
    }

    /**
     * Orders the calling thread, whose {@code invokeAny} returned {@code value}, after the task that returned it.
     * After the ones that had failed by then too, where the call goes on to the next when it saw each fail. Another
     * that returned the very same value counts as well, since the call does not say whose it was, and so does one that
     * failed in the instant before the call took the value: its place is given before its future can be taken.
     */
    @SuppressWarnings("ReferenceEquality") // the very object returned
    void anyReturned(@Nullable Object value) {
        int last = 0;
        for (Member member : members) {
            if (member != null && member.place > last && !member.failed
                    && member.value == value) { // NOPMD CompareObjectsWithEquals - identity
                last = member.place;
            }
        }
        boolean failuresToo = AgentConcurrencyUtilHooks.looksAtEachFailure(executor);
        List<Outcome> seen = new ArrayList<>();
        for (Member member : members) {
            if (member != null && member.place > 0 && member.place <= last
                    && (member.failed ? failuresToo : member.value == value)) { // NOPMD CompareObjectsWithEquals - identity
                seen.add(member.handed.outcome);
            }
        }
        FinishedFutures.observedAll(seen);
    }

    /** Orders the calling thread, whose {@code invokeAny} threw what the last task to fail did, after all that failed. */
    void allFailed() {
        List<Outcome> seen = new ArrayList<>();
        for (Member member : members) {
            if (member != null && member.place > 0 && member.failed) {
                seen.add(member.handed.outcome);
            }
        }
        FinishedFutures.observedAll(seen);
    }
}
