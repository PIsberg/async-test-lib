package com.example.agentfixture;

/**
 * Maintenance tasks of {@link ListenerBus}, a separate class in the bus's own package, as Caffeine
 * keeps its maintenance tasks beside its cache (#2184).
 */
final class BusTasks {

    private static final Object TIDY_LOCK = new Object();
    private static int tidied;

    private BusTasks() {
    }

    /** {@return a task that takes a lock of its own} */
    static Runnable tidy() {
        return () -> {
            synchronized (TIDY_LOCK) {
                tidied++;
            }
        };
    }
}
