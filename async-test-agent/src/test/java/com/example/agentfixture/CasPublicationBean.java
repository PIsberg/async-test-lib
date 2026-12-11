package com.example.agentfixture;

import java.util.concurrent.atomic.AtomicReference;

/**
 * A circuit breaker's state machine (#1961), Sentinel's shape: the state is published by a
 * compareAndSet and the time a reader checks it against is a volatile field. {@code between} runs
 * after the swap, so a test can let a reader in at the moment Sentinel's readers got in.
 */
public class CasPublicationBean {

    /** The breaker's states. */
    public enum State { CLOSED, OPEN }

    private final AtomicReference<State> state = new AtomicReference<>(State.CLOSED);
    private volatile long nextRetry;

    /**
     * The bug: opens, then stamps the retry time.
     *
     * @param stamp   the time before which the breaker must stay open
     * @param between what runs after the swap
     * @return whether this call opened the breaker
     */
    public boolean openThenStamp(long stamp, Runnable between) {
        if (state.compareAndSet(State.CLOSED, State.OPEN)) {
            between.run();
            nextRetry = stamp;
            return true;
        }
        return false;
    }

    /**
     * The fix: stamps the retry time, then opens.
     *
     * @param stamp   the time before which the breaker must stay open
     * @param between what runs after the swap
     * @return whether this call opened the breaker
     */
    public boolean stampThenOpen(long stamp, Runnable between) {
        nextRetry = stamp;
        if (state.compareAndSet(State.CLOSED, State.OPEN)) {
            between.run();
            return true;
        }
        return false;
    }

    /**
     * Opens through an update function, then stamps: a computed value, not a state transition a
     * compareAndSet published, so it is not judged.
     *
     * @param stamp   the time before which the breaker must stay open
     * @param between what runs after the update
     */
    public void updateThenStamp(long stamp, Runnable between) {
        state.updateAndGet(s -> State.OPEN);
        between.run();
        nextRetry = stamp;
    }

    /**
     * {@return whether an open breaker may try again at {@code now}}
     *
     * @param now the time asked about
     */
    public boolean retryDue(long now) {
        return state.get() == State.OPEN && now >= nextRetry;
    }
}
