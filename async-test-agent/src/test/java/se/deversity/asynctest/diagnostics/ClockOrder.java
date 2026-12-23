package se.deversity.asynctest.diagnostics;

/** Hands the package-private order of two stamps to the agent's tests. */
public final class ClockOrder {

    private ClockOrder() {
    }

    /** {@return whether what {@code earlierThread} did at {@code earlier} happens before {@code later}} */
    public static boolean ordered(long earlierThread, HappensBefore.Stamp earlier,
                                  long laterThread, HappensBefore.Stamp later) {
        return HappensBefore.ordered(earlierThread, earlier, laterThread, later);
    }
}
