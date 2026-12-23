package com.example.agentfixture;

import com.example.agentfixture.audit.AuditTrail;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * A bus that notifies its listeners either under its own monitor or after releasing it, recording
 * nothing (#2184). The listener comes from {@link AuditTrail} and takes a lock of its own, so
 * notifying it under the bus's monitor is the open-call hazard; notifying it from a copy taken under
 * the monitor and called after it is the fix.
 */
public class ListenerBus {

    private final List<Consumer<String>> listeners = new ArrayList<>();

    /** Registers one {@link AuditTrail} listener. */
    public ListenerBus() {
        listeners.add(new AuditTrail().listener());
    }

    /** Notifies every listener while holding this bus's monitor: the defect. */
    public synchronized void publishUnderTheLock() {
        for (Consumer<String> listener : listeners) {
            listener.accept("event");
        }
    }

    private final Runnable pause = new AuditTrail().pause();

    /** Runs another class's pausing task while holding this bus's monitor. */
    public synchronized void pauseUnderTheLock() {
        pause.run();
    }

    private final Runnable tidy = BusTasks.tidy();
    /**
     * Runs a task of the bus's own package under the monitor, which takes another lock: the
     * component's own code, not an alien callback, whatever it locks.
     */
    public synchronized void tidyUnderTheLock() {
        tidy.run();
    }

    /** Copies the listeners under the monitor and notifies them after releasing it: the fix. */
    public void publishAfterTheLock() {
        List<Consumer<String>> copy;
        synchronized (this) {
            copy = new ArrayList<>(listeners);
        }
        for (Consumer<String> listener : copy) {
            listener.accept("event");
        }
    }
}
