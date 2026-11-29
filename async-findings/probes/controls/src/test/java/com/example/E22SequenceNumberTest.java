package com.example;

import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * HttpCore 5.5 LaxConnPool releaseSeqNum shape: a lease reads a sequence number to detect a release that
 * raced it; a release bumps it with incrementAndGet. The bump never depends on the earlier read.
 */
class E22SequenceNumberTest {
    static final class Pool {
        private final AtomicLong releaseSeqNum = new AtomicLong();
        private final ConcurrentLinkedDeque<Integer> available = new ConcurrentLinkedDeque<>();

        Integer lease() {
            long releaseState = releaseSeqNum.get();
            Integer e = available.pollFirst();
            if (e == null && releaseState != releaseSeqNum.get()) {
                e = available.pollFirst();
            }
            return e == null ? 0 : e;
        }

        void release(Integer e) {
            available.addFirst(e);
            releaseSeqNum.incrementAndGet();
        }
    }

    private Pool pool;

    @BeforeEach void setUp() { pool = new Pool(); }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void leaseRelease() {
        pool.release(pool.lease());
    }
}
