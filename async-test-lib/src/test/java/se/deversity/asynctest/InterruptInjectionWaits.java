package se.deversity.asynctest;

/**
 * Waits for {@code InterruptInjectionFlagTest} and {@code InterruptInjectionLateTaskTest} in
 * {@code se.deversity.asynctest.runner}, from outside that package: the injector interrupts only a worker whose first frame outside the JDK is not the
 * runner's own (#2149 review).
 */
public final class InterruptInjectionWaits {

    private InterruptInjectionWaits() {
    }

    /**
     * Sleeps as a body would, and on an interrupt restores the flag and returns.
     *
     * @param millis how long to sleep when no interrupt comes
     * @return whether the sleep was interrupted
     */
    public static boolean sleepRestoringTheFlag(long millis) {
        try {
            Thread.sleep(millis);
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return true;
        }
    }
}
