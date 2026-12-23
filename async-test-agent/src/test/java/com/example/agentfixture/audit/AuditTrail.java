package com.example.agentfixture.audit;

import java.util.function.Consumer;

/**
 * A listener another class hands to {@link ListenerBus}: it records each event under a lock of its
 * own, which is what makes notifying it under the bus's lock a lock-order hazard (#2184).
 */
public class AuditTrail {

    private final Object entriesLock = new Object();
    private int entries;

    /** {@return the listener: a lambda declared here, in another package than the bus} */
    public Consumer<String> listener() {
        return event -> {
            synchronized (entriesLock) {
                entries++;
            }
        };
    }

    /** {@return a task that pauses, as a listener flushing to a slow sink would} */
    public Runnable pause() {
        return () -> {
            try {
                Thread.sleep(1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
    }

    /** {@return how many events were recorded} */
    public int entries() {
        synchronized (entriesLock) {
            return entries;
        }
    }
}
