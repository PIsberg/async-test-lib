package se.deversity.asynctest.example.service;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * A small event bus.
 *
 * <p>{@link #closedCalls} calls each listener inside the bus's own monitor, so a listener that
 * takes a lock of its own does it under the bus's, and a thread that holds that lock and then
 * subscribes deadlocks with a publisher. {@link #openCalls} copies the listener list under the
 * monitor and calls the listeners after releasing it. {@link Probe} is where a test watches each
 * call.
 */
public final class EventBus {

    /** Told around each listener call. */
    public interface Probe {
        /** A probe that watches nothing. */
        Probe NONE = new Probe() { };

        /**
         * A listener is about to run.
         *
         * @param bus the bus whose monitor guards the listener list
         */
        default void beforeListener(EventBus bus) { }

        /** The listener returned. */
        default void afterListener() { }
    }

    private final boolean openCalls;
    private final Probe probe;
    private final List<Consumer<String>> listeners = new ArrayList<>();

    private EventBus(boolean openCalls, Probe probe) {
        this.openCalls = openCalls;
        this.probe = probe;
    }

    /**
     * @param probe where a test watches
     * @return a bus that calls listeners inside its monitor
     */
    public static EventBus closedCalls(Probe probe) {
        return new EventBus(false, probe);
    }

    /**
     * @param probe where a test watches
     * @return a bus that calls listeners after releasing its monitor
     */
    public static EventBus openCalls(Probe probe) {
        return new EventBus(true, probe);
    }

    /** @param listener called with every published event */
    public synchronized void subscribe(Consumer<String> listener) {
        listeners.add(listener);
    }

    /** @param event delivered to every listener */
    public void publish(String event) {
        List<Consumer<String>> snapshot;
        synchronized (this) {
            if (!openCalls) {
                for (Consumer<String> l : listeners) {
                    call(l, event);
                }
                return;
            }
            snapshot = List.copyOf(listeners);
        }
        for (Consumer<String> l : snapshot) {
            call(l, event);
        }
    }

    private void call(Consumer<String> listener, String event) {
        probe.beforeListener(this);
        try {
            listener.accept(event);
        } finally {
            probe.afterListener();
        }
    }
}
