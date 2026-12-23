package se.deversity.asynctest;

import java.util.Arrays;

/**
 * Numbers what a pool thread is lent for, so that one stage function, timer task or coroutine step is
 * told from the next on the same thread (#2277). A task the agent handed over has an id of its own.
 *
 * <p>A function that runs inline inside another gets a number of its own, and the outer one has its
 * number back afterwards (#2280): what it read before is still its own read.
 */
final class LoanNumbers {

    private static final ThreadLocal<LoanNumbers> MINE = ThreadLocal.withInitial(LoanNumbers::new);

    /** The last number given, counted down so that it is no task's id. */
    private long last;
    private long current;
    /** The numbers {@link #end} puts back, the first {@link #depth} entries. */
    private long[] outer = new long[4];
    private int depth;

    private LoanNumbers() {
    }

    /** Starts a piece of work, under a new number when the thread is {@code lent} for it. */
    static void begin(boolean lent) {
        MINE.get().push(lent);
    }

    /** Ends what the matching {@link #begin} started. */
    static void end() {
        MINE.get().pop();
    }

    /** {@return the number of the calling thread's loan, 0 when it has none} */
    static long current() {
        return MINE.get().current;
    }

    private void push(boolean lent) {
        if (depth == outer.length) {
            outer = Arrays.copyOf(outer, depth * 2);
        }
        outer[depth] = current;
        depth++;
        if (lent) {
            last--;
            current = last;
        }
    }

    private void pop() {
        if (depth > 0) {
            depth--;
            current = outer[depth];
        }
    }
}
