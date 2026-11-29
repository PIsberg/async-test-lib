package com.example.agentfixture;

import java.util.ArrayList;
import java.util.List;

/**
 * greenrobot EventBus's {@code FIND_STATE_POOL}, cut to its shape (#1596): scratch objects kept in
 * an array that is read and written only under the array's own monitor. A thread takes one, fills
 * it, and gives it back cleared; the next taker gets it under the same monitor, so every write of
 * the previous owner precedes it. Woven because it lives in this package.
 */
public final class PooledScratchFinder {

    /** The pooled object, with a plain field and a plain collection. */
    public static final class Scratch {
        public Class<?> clazz;
        public final List<String> found = new ArrayList<>();
        public int uses;

        void recycle() {
            clazz = null;
            found.clear();
        }
    }

    private final Scratch[] pool = new Scratch[4];

    /** Takes a pooled scratch, or a new one when the pool is empty. */
    public Scratch take() {
        synchronized (pool) {
            for (int i = 0; i < pool.length; i++) {
                if (pool[i] != null) {
                    Scratch s = pool[i];
                    pool[i] = null;
                    return s;
                }
            }
        }
        return new Scratch();
    }

    /** Clears {@code s} and puts it back. */
    public void giveBack(Scratch s) {
        s.recycle();
        synchronized (pool) {
            for (int i = 0; i < pool.length; i++) {
                if (pool[i] == null) {
                    pool[i] = s;
                    return;
                }
            }
        }
    }

    /** One lookup: take, fill, read, give back. Correct. */
    public int find(Class<?> c) {
        Scratch s = take();
        s.clazz = c;
        s.uses = s.uses + 1;
        s.found.add(c.getName());
        int n = s.found.size();
        giveBack(s);
        return n;
    }

    /** The same lookup that keeps using the scratch after giving it back: a race with the next taker. */
    public int findThenKeepUsing(Class<?> c) {
        Scratch s = take();
        s.uses = s.uses + 1;
        giveBack(s);
        s.uses = s.uses + 1;
        return s.uses;
    }

    /** Takes the first pooled scratch without the monitor and bumps it: nothing orders the bump. */
    public int bumpPeekedWithoutTheMonitor() {
        Scratch s = pool[0];
        if (s == null) {
            return -1;
        }
        s.uses = s.uses + 1;
        return s.uses;
    }
}
