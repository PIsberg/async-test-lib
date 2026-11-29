package com.example;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * greenrobot EventBus 3.3.1 SubscriberMethodFinder FIND_STATE_POOL shape: scratch objects taken from and
 * returned to an array under synchronized (pool); their fields and list are used outside the lock by the
 * one thread that holds the object. The pool monitor orders every hand-off.
 */
class E24PooledHandOffTest {
    static final class Scratch {
        Class<?> clazz;
        final List<String> found = new ArrayList<>();
        void recycle() { clazz = null; found.clear(); }
    }

    static final class Finder {
        private final Scratch[] pool = new Scratch[4];

        Scratch take() {
            synchronized (pool) {
                for (int i = 0; i < pool.length; i++) {
                    if (pool[i] != null) { Scratch s = pool[i]; pool[i] = null; return s; }
                }
            }
            return new Scratch();
        }

        void giveBack(Scratch s) {
            s.recycle();
            synchronized (pool) {
                for (int i = 0; i < pool.length; i++) {
                    if (pool[i] == null) { pool[i] = s; return; }
                }
            }
        }

        int find(Class<?> c) {
            Scratch s = take();
            s.clazz = c;
            s.found.add(c.getName());
            int n = s.found.size() + (s.clazz == c ? 0 : 1);
            giveBack(s);
            return n;
        }
    }

    private Finder finder;

    @BeforeEach void setUp() { finder = new Finder(); }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void find() {
        finder.find(String.class);
    }
}
