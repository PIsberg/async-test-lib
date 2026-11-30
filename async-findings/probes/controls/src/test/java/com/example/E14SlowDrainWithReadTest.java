package com.example;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** ConcurrentLinkedHashMap 1.4.2 drainStatus protocol, copied with the read path drainOnReadIfNeeded takes: only the eviction-lock holder sets PROCESSING and CASes it back. */
class E14SlowDrainWithReadTest {
    enum Status { IDLE, REQUIRED, PROCESSING }

    static final class Drainer {
        final AtomicReference<Status> drainStatus = new AtomicReference<>(Status.IDLE);
        final ReentrantLock evictionLock = new ReentrantLock();
        final ConcurrentLinkedQueue<Runnable> writeBuffer = new ConcurrentLinkedQueue<>();

        void afterWrite(Runnable task) {
            writeBuffer.add(task);
            drainStatus.lazySet(Status.REQUIRED);
            tryToDrainBuffers();
        }

        void afterRead() {
            Status status = drainStatus.get();
            if (status == Status.REQUIRED) {
                tryToDrainBuffers();
            }
        }

        void tryToDrainBuffers() {
            if (evictionLock.tryLock()) {
                try {
                    drainStatus.lazySet(Status.PROCESSING);
                    Runnable r;
                    while ((r = writeBuffer.poll()) != null) {
                        r.run();
                    }
                } finally {
                    drainStatus.compareAndSet(Status.PROCESSING, Status.IDLE);
                    evictionLock.unlock();
                }
            }
        }
    }

    private Drainer drainer;

    @BeforeEach void setUp() { drainer = new Drainer(); }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void drain() {
        drainer.afterRead();
        drainer.afterWrite(() -> {
            for (int i = 0; i < 2_000; i++) {
                Thread.onSpinWait();
            }
        });
    }
}
