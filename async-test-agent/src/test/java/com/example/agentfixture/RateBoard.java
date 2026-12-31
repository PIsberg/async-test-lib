package com.example.agentfixture;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/** Rates in a map, and a lock around the listeners told of a change (#2344). */
public class RateBoard {

    private final Map<String, Integer> rates = new ConcurrentHashMap<>();
    private final ReentrantLock listeners = new ReentrantLock();

    /** Takes the lock while the map holds the key. */
    public void updateAndTell(String currency) {
        rates.compute(currency, (key, old) -> {
            listeners.lock();
            try {
                return old == null ? 1 : old + 1;
            } finally {
                listeners.unlock();
            }
        });
    }

    /** The deadlock's other half: updates the key while holding the lock. */
    public void resetUnderTheLock(String currency) {
        listeners.lock();
        try {
            rates.put(currency, 0);
        } finally {
            listeners.unlock();
        }
    }

    /** The fix: the lock is taken once the map has let the key go. */
    public void updateThenTell(String currency) {
        rates.merge(currency, 1, Integer::sum);
        listeners.lock();
        listeners.unlock();
    }
}
