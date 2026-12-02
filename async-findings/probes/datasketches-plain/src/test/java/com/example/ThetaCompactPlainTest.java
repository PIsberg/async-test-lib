package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.datasketches.theta.UpdatableThetaSketch;
import org.junit.jupiter.api.Test;

/** Plain JUnit, raw threads, no async-test-lib and no agent: compact() on a shared concurrent theta sketch while writers update it. */
class ThetaCompactPlainTest {
    @Test
    void compactWhileWriting() throws Exception {
        UpdatableThetaSketch shared = UpdatableThetaSketch.builder().setNominalEntries(1 << 15).buildShared();
        AtomicLong next = new AtomicLong();
        AtomicInteger thrown = new AtomicInteger();
        AtomicInteger reads = new AtomicInteger();
        StackTraceElement[][] first = new StackTraceElement[1][];
        String[] firstMsg = new String[1];
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> ts = new ArrayList<>();
        for (int w = 0; w < 4; w++) {
            ts.add(new Thread(() -> {
                UpdatableThetaSketch l = UpdatableThetaSketch.builder().setNominalEntries(1 << 15).buildLocal(shared);
                try { start.await(); } catch (InterruptedException e) { return; }
                for (int i = 0; i < 4000; i++) l.update(next.getAndIncrement());
            }));
        }
        for (int r = 0; r < 2; r++) {
            ts.add(new Thread(() -> {
                try { start.await(); } catch (InterruptedException e) { return; }
                for (int i = 0; i < 2000; i++) {
                    try { shared.compact(); reads.incrementAndGet(); } catch (Throwable t) {
                        if (thrown.getAndIncrement() == 0) { first[0] = t.getStackTrace(); firstMsg[0] = String.valueOf(t); }
                    }
                }
            }));
        }
        ts.forEach(Thread::start);
        start.countDown();
        for (Thread t : ts) t.join();
        System.out.println("PLAIN reads_ok=" + reads.get() + " thrown=" + thrown.get() + " first=" + firstMsg[0]);
        if (first[0] != null) for (int i = 0; i < Math.min(10, first[0].length); i++) System.out.println("PLAIN   at " + first[0][i]);
        assertEquals(0, thrown.get(), "compact() calls that threw");
    }
}
