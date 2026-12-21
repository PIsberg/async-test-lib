package com.example.agentfixture;

/**
 * The racy single-check cache on an {@code int} field, the shape of {@code String.hashCode()}, and
 * the shapes that look like it and are wrong (#1252).
 *
 * <p>{@code atMiss} runs between the check and the store, so a test can hold two threads there and
 * make both miss.
 */
public final class CachedHashBean {

    private final String text = "probe";
    private int hash;
    private int perCaller;
    private int count;
    private int state;
    private int peeked;
    private int readTwice;

    /** {@return the hash of final state, computed again by every thread that misses} Correct. */
    public int cachedHash(Runnable atMiss) {
        int h = hash;
        if (h == 0) {
            atMiss.run();
            h = text.hashCode();
            hash = h;
        }
        return h;
    }

    /** {@return a value that depends on who computes it}, so the callers disagree for good. */
    public int cachedPerCaller(Runnable atMiss, String mine) {
        int h = perCaller;
        if (h == 0) {
            atMiss.run();
            h = mine.hashCode();
            perCaller = h;
        }
        return h;
    }

    /** {@return the count after adding one} Every racing thread stores the same 1: a lost update. */
    public int countOne(Runnable atMiss) {
        int c = count;
        atMiss.run();
        c = c + 1;
        count = c;
        return c;
    }

    /** Starts once, it hopes: every racing thread stores the same state and starts. */
    public void start(Runnable starting, String running) {
        if (state == 0) {
            starting.run();
            state = running.length();
        }
    }

    /** {@return a cached hash another method reads with no check} */
    public int cachedPeeked(Runnable atMiss) {
        int h = peeked;
        if (h == 0) {
            atMiss.run();
            h = text.hashCode();
            peeked = h;
        }
        return h;
    }

    /** {@return the cached hash, or 0 when this thread sees none yet} */
    public int peek() {
        return peeked;
    }

    /** {@return the hash, read again after the check}, which may still see 0. */
    public int cachedReadTwice(Runnable atMiss) {
        if (readTwice == 0) {
            atMiss.run();
            readTwice = text.hashCode();
        }
        return readTwice;
    }
}
