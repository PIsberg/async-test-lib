package com.example.corpus;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * The dispatcher of the alien-call agent pair (#2184). Its listener comes from another package,
 * which is what makes calling it alien.
 */
final class CorpusListenerBus {

    private final List<Consumer<String>> listeners = new ArrayList<>();

    CorpusListenerBus(Consumer<String> listener) {
        listeners.add(listener);
    }

    /** Notifies the listeners while holding this bus's monitor. */
    synchronized void publishUnderTheLock() {
        for (Consumer<String> listener : listeners) {
            listener.accept("event");
        }
    }

    /** Copies the listeners under the monitor and notifies them after releasing it. */
    void publishAfterTheLock() {
        List<Consumer<String>> copy;
        synchronized (this) {
            copy = new ArrayList<>(listeners);
        }
        for (Consumer<String> listener : copy) {
            listener.accept("event");
        }
    }
}
