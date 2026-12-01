package com.example;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import se.deversity.asynctest.AsyncTest;

/** E31: the silent twin of E30; the queue is a field of the executor. */
class ConcurrentFieldControlTest {
    static final class FieldExec implements Executor {
        private final ConcurrentLinkedQueue<Runnable> q = new ConcurrentLinkedQueue<>();
        @Override public void execute(Runnable r) { q.add(r); }
        void drain() { Runnable r; while ((r = q.poll()) != null) r.run(); }
    }

    private final FieldExec e31 = new FieldExec();
    private static volatile int sink;

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 120_000)
    void e31FieldQueue() {
        e31.execute(() -> sink++);
        e31.drain();
    }
}
