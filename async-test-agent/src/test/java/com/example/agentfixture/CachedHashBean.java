package com.example.agentfixture;

/**
 * The racy single-check cache on an {@code int} field, the shape of {@code String.hashCode()}, and
 * the shapes that look like it and are wrong (#1252).
 *
 * <p>{@code atMiss} runs between the check and the store, so a test can hold two threads there and
 * make both miss. The caches run it inside the computing call: a call made for its effect alone, next
 * to the store, is not the idiom.
 */
public final class CachedHashBean {

    private final String text = "probe";
    private int hash;
    private int perCaller;
    private int count;
    private int state;
    private int peeked;
    private int readTwice;
    private int startedAs;

    private static int hashOf(String value, Runnable atMiss) {
        atMiss.run();
        return value.hashCode();
    }

    /** {@return the hash of final state, computed again by every thread that misses} Correct. */
    public int cachedHash(Runnable atMiss) {
        int h = hash;
        if (h == 0) {
            h = hashOf(text, atMiss);
            hash = h;
        }
        return h;
    }

    /** {@return a value that depends on who computes it}, so the callers disagree for good. */
    public int cachedPerCaller(Runnable atMiss, String mine) {
        int h = perCaller;
        if (h == 0) {
            h = hashOf(mine, atMiss);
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

    /** {@return the state it saw} Starts once, it hopes, and answers what it checked, as a cache does. */
    public int startAndAnswer(Runnable starting, String running) {
        int s = startedAs;
        if (s == 0) {
            startedAs = running.length();
            starting.run();
        }
        return s;
    }

    /** {@return a cached hash another method reads with no check} */
    public int cachedPeeked(Runnable atMiss) {
        int h = peeked;
        if (h == 0) {
            h = hashOf(text, atMiss);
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
            readTwice = hashOf(text, atMiss);
        }
        return readTwice;
    }
}
