package com.example.agentfixture;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.Inflater;

/**
 * One {@code Inflater} two workers share, ended by one of them while the other still uses it, or
 * ended by both once both are done (#2200). It records nothing: the woven {@code setInput} and
 * {@code end()} calls are the only feed.
 */
public final class SharedInflaterEnder {

    private final Inflater inflater = new Inflater();
    private final AtomicBoolean enderClaimed = new AtomicBoolean();
    private final CountDownLatch ended = new CountDownLatch(1);
    private final CyclicBarrier bothUsed = new CyclicBarrier(2);

    /**
     * The bug: the first worker ends the inflater it shares, and the other uses it afterwards, with
     * nothing in between telling it the inflater is gone. The call throws, as one on an ended
     * inflater does.
     */
    public void endWhileTheOtherInflates() throws InterruptedException {
        if (enderClaimed.compareAndSet(false, true)) {
            inflater.end();
            ended.countDown();
            return;
        }
        if (!ended.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("the ender never ended");
        }
        try {
            inflater.setInput(new byte[] {1, 2, 3});
        } catch (NullPointerException expected) {
            // "Inflater has been closed": what the race costs a real user
        }
    }

    /**
     * The fix: both workers use it, wait for each other, then both end it. An inflater's end is
     * idempotent, so the second end is no teardown and nothing is used after it.
     */
    public void useThenEndTogether() throws Exception {
        inflater.setInput(new byte[] {1, 2, 3});
        bothUsed.await(10, TimeUnit.SECONDS);
        inflater.end();
    }
}
