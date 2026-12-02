package com.example;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import se.deversity.asynctest.AsyncTest;

/**
 * E30 vs E31. gRPC's ClientCalls.ThreadlessExecutor extends ConcurrentLinkedQueue and implements Executor.
 * E30 is the same shape; E31 holds the same queue in a field. Both are thread-safe, so a correct detector is silent on both.
 */
class ConcurrentSubclassControlTest {
    static final class SubclassExec extends ConcurrentLinkedQueue<Runnable> implements Executor {
        @Override public void execute(Runnable r) { add(r); }
        void drain() { Runnable r; while ((r = poll()) != null) r.run(); }
    }

    static final class FieldExec implements Executor {
        private final ConcurrentLinkedQueue<Runnable> q = new ConcurrentLinkedQueue<>();
        @Override public void execute(Runnable r) { q.add(r); }
        void drain() { Runnable r; while ((r = q.poll()) != null) r.run(); }
    }

    private final SubclassExec e30 = new SubclassExec();
    private final FieldExec e31 = new FieldExec();
    private static volatile int sink;

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 120_000)
    void e30SubclassOfConcurrentQueue() {
        e30.execute(() -> sink++);
        e30.drain();
    }
}
