package se.deversity.asynctest.telemetry;

import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * What one {@link ControlledSchedule} saw at work beside its round, on threads it does not control: pieces of the run's own
 * work, which cost the round its replay, and the first thread that nothing connects to the run, which costs it nothing but a
 * name in the line about the seed. The threads that count are in no round, so nothing here takes the schedule's lock.
 */
final class OutsideWork {

    private static final AtomicLong NUMBERS = new AtomicLong();

    /** The {@link #number} of the round that last counted what the calling thread runs; no round, which a pool thread would keep. */
    private static final ThreadLocal<Long> COUNTED_IN = new ThreadLocal<>();

    /** Tells this round from every other of the JVM, for {@link #COUNTED_IN}. */
    private final long number = NUMBERS.incrementAndGet();

    /** Pieces of the run's work beside the round, started in it (#2297) or left over (#2308). */
    private final AtomicInteger counted = new AtomicInteger();

    /** What {@link UnwrappedTasks} has for this round's run; empty for a round of no run. Set before the round can be found. */
    Set<Class<?>> unwrapped = Set.of();

    /** The first thread seen in woven code that nothing connects to the run (#2321). */
    private volatile @Nullable String stranger;

    /** Counts a piece of the run's work that the calling thread runs. */
    void count() {
        counted.incrementAndGet();
        COUNTED_IN.set(number);
    }

    /** {@return how many pieces of the run's work were counted} */
    int counted() {
        return counted.get();
    }

    /** {@return whether this round was the last to count what the calling thread runs} */
    boolean hasCountedThisThread() {
        Long last = COUNTED_IN.get();
        return last != null && last == number;
    }

    /** {@return the name of the first thread that nothing connects to the run, or {@code null} for none} */
    @Nullable String stranger() {
        return stranger;
    }

    /**
     * Counts a task of {@link UnwrappedTasks}, once a round, at a woven call of the thread that runs it, which
     * nobody knows (#2313). The stack is read only while a round is open whose run handed over such a task, and
     * not at each point. Any other thread of the program costs the round nothing but its name in the line about
     * the seed: it may be at work for the body after all, which nothing here can tell (#2321).
     *
     * @param rounds the open rounds that are of a run
     */
    static void countUnwrapped(Collection<ControlledSchedule> rounds) {
        boolean asked = false;
        boolean looking = false;
        for (ControlledSchedule round : rounds) {
            OutsideWork beside = round.beside;
            if (beside.hasCountedThisThread()) {
                continue;
            }
            if (!beside.unwrapped.isEmpty()) {
                looking = asked ? looking : UnwrappedTasks.looksNow(NUMBERS.get());
                asked = true;
                if (looking && UnwrappedTasks.runsOneOf(beside.unwrapped)) {
                    beside.count();
                    return;
                }
            }
            beside.meetsAStranger();
        }
    }

    private void meetsAStranger() {
        if (stranger == null) {
            Thread thread = Thread.currentThread();
            stranger = thread.getName().isEmpty() ? "#" + thread.threadId() : thread.getName(); // a virtual one has no name
        }
    }
}
