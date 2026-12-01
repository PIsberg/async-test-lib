package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.datasketches.theta.UpdatableThetaSketch;
import org.junit.jupiter.api.Test;

/** Bounds the compact() finding: getEstimate() while writing (the documented query), and compact() once writers are done. */
class ThetaQueryPlainTest {
    private static UpdatableThetaSketch run(boolean readEstimateDuringWrites, AtomicInteger thrown) throws Exception {
        UpdatableThetaSketch shared = UpdatableThetaSketch.builder().setNominalEntries(1 << 15).buildShared();
        AtomicLong next = new AtomicLong();
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> ts = new ArrayList<>();
        for (int w = 0; w < 4; w++) {
            ts.add(new Thread(() -> {
                UpdatableThetaSketch l = UpdatableThetaSketch.builder().setNominalEntries(1 << 15).buildLocal(shared);
                try { start.await(); } catch (InterruptedException e) { return; }
                for (int i = 0; i < 4000; i++) l.update(next.getAndIncrement());
            }));
        }
        if (readEstimateDuringWrites) {
            for (int r = 0; r < 2; r++) {
                ts.add(new Thread(() -> {
                    try { start.await(); } catch (InterruptedException e) { return; }
                    for (int i = 0; i < 20000; i++) {
                        try { shared.getEstimate(); shared.getRetainedEntries(); shared.getUpperBound(2); } catch (Throwable t) { thrown.incrementAndGet(); }
                    }
                }));
            }
        }
        ts.forEach(Thread::start);
        start.countDown();
        for (Thread t : ts) t.join();
        return shared;
    }

    @Test
    void getEstimateWhileWriting() throws Exception {
        AtomicInteger thrown = new AtomicInteger();
        run(true, thrown);
        System.out.println("PLAIN getEstimate/getRetainedEntries/getUpperBound while writing: thrown=" + thrown.get());
        assertEquals(0, thrown.get());
    }

    @Test
    void compactAfterWriters() throws Exception {
        UpdatableThetaSketch shared = run(false, new AtomicInteger());
        Thread.sleep(500); // let the background propagation drain
        int ok = 0;
        for (int i = 0; i < 1000; i++) { shared.compact(); ok++; }
        System.out.println("PLAIN compact() after writers done: ok=" + ok + " estimate=" + shared.getEstimate());
    }
}
