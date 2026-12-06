package com.example;

import java.util.concurrent.locks.ReentrantLock;
import se.deversity.asynctest.AsyncTest;

/** Control: instance fields read and written only while holding one static ReentrantLock that lives in another class (as in okio.AsyncTimeout), by 8 workers sharing one instance. Nothing is racy. */
class GuardedTest {
    static final class Registry { static final ReentrantLock lock = new ReentrantLock(); static Object sentinel; }
    static final class Item { long timeoutAt;
        void schedule(long now) { Registry.lock.lock(); try { timeoutAt = now + 5; if (Registry.sentinel == null) Registry.sentinel = new Object(); } finally { Registry.lock.unlock(); } }
        long remaining(long now) { Registry.lock.lock(); try { return timeoutAt - now; } finally { Registry.lock.unlock(); } } }
    static final Item item = new Item();

    @AsyncTest(threads = 8, invocations = 300, detectAll = true, timeoutMs = 120_000, useVirtualThreads = false)
    void guarded() { long t = System.nanoTime(); item.schedule(t); item.remaining(t); }
}
