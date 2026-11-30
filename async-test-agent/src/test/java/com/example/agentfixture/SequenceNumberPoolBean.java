package com.example.agentfixture;

import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * HttpCore 5.5 {@code LaxConnPool.PerRoutePool}'s change counter (#1611): a lease reads the counter
 * to notice a release that raced it, and a release bumps it on every path. The bump depends on no
 * read, so it cannot be the act half of a check-then-act. {@link #admit()} and
 * {@link #admitThroughAHelper()} are the shape the rule keeps (#1249): there the read decides whether
 * the increment runs.
 */
public class SequenceNumberPoolBean {

    private static final int LIMIT = 1_000_000;

    private final AtomicLong releaseSeqNum = new AtomicLong();
    private final AtomicInteger releases = new AtomicInteger();
    private final AtomicInteger admitted = new AtomicInteger();
    private final ConcurrentLinkedDeque<Integer> available = new ConcurrentLinkedDeque<>();

    public Integer lease() {
        long releaseState = releaseSeqNum.get();
        int releasesSeen = releases.intValue();
        Integer e = available.pollFirst();
        if (e == null && (releaseState != releaseSeqNum.get() || releasesSeen != releases.get())) {
            e = available.pollFirst();
        }
        return e == null ? 0 : e;
    }

    public void release(Integer e) {
        available.addFirst(e);
        releaseSeqNum.incrementAndGet();
        releases.getAndIncrement();
    }

    public boolean admit() {
        if (admitted.get() < LIMIT) {
            admitted.incrementAndGet();
            return true;
        }
        return false;
    }

    public boolean admitThroughAHelper() {
        if (belowLimit()) {
            admitted.addAndGet(1);
            return true;
        }
        return false;
    }

    public boolean admitOnIntValue() {
        if (admitted.intValue() < LIMIT) {
            admitted.getAndAdd(1);
            return true;
        }
        return false;
    }

    private boolean belowLimit() {
        return admitted.get() < LIMIT;
    }
}
