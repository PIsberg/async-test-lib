package com.example.agentfixture;

import java.util.Arrays;

/**
 * A promise's listener list, the shape of Netty's {@code DefaultPromise} and
 * {@code DefaultFutureListeners} (#1814). Adding a listener changes the list object in place under
 * the promise's monitor; notifying takes the list out of its field under the same monitor, leaving
 * {@code null}, and reads it after letting go. Every add happened before the take, since an add
 * finds the list only in the field and the take empties it. The broken twins read a list still in
 * the field, or add to the list after letting go of the monitor.
 */
public final class ListenerPromiseBean {

    /** A growing array of listeners, changed in place. */
    public static final class Listeners {
        private Object[] items = new Object[2];
        private int size;

        void add(Object listener) {
            Object[] current = items;
            int n = size;
            if (n == current.length) {
                current = Arrays.copyOf(current, n * 2);
                items = current;
            }
            current[n] = listener;
            size = n + 1;
        }

        int count() {
            Object[] current = items;
            int n = size;
            int counted = 0;
            for (int i = 0; i < n; i++) {
                if (current[i] != null) {
                    counted++;
                }
            }
            return counted;
        }
    }

    private Listeners listeners;

    /** Adds {@code listener} under this promise's monitor, through a helper as Netty does. */
    public void addListener(Object listener) {
        synchronized (this) {
            addListener0(listener);
        }
    }

    private void addListener0(Object listener) {
        if (listeners == null) {
            listeners = new Listeners();
        }
        listeners.add(listener);
    }

    /** {@return how many listeners were notified} Takes the list under the monitor, reads it after. */
    public int notifyListeners() {
        Listeners taken;
        synchronized (this) {
            taken = listeners;
            listeners = null;
        }
        return taken == null ? 0 : taken.count();
    }

    /** {@return how many listeners were seen} Broken: reads the list it left in the field. */
    public int notifyWithoutTaking() {
        Listeners seen;
        synchronized (this) {
            seen = listeners;
        }
        return seen == null ? 0 : seen.count();
    }

    /** Broken: gets the list under the monitor, then adds to it after letting go. */
    public void addAfterTheLock(Object listener) {
        Listeners current;
        synchronized (this) {
            if (listeners == null) {
                listeners = new Listeners();
            }
            current = listeners;
        }
        current.add(listener);
    }
}
