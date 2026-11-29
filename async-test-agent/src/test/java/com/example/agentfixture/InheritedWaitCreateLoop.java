package com.example.agentfixture;

import java.util.concurrent.atomic.AtomicLong;

/**
 * commons-pool2 2.13.1's {@code GenericObjectPool.create(Duration)} loop, reduced (#1607). Never
 * executed: a boxed predicate, a counter checked under the lock, and the inherited wait in one arm
 * of an {@code if}, followed by a forward jump to the monitor exit.
 */
public class InheritedWaitCreateLoop extends InheritedWaitPoolBase {
    private final AtomicLong createCount = new AtomicLong();
    private long makeObjectCount;

    /**
     * {@return whether an object may be made}
     *
     * @param max the pool's capacity
     * @throws InterruptedException if interrupted while waiting
     */
    Boolean create(int max) throws InterruptedException {
        Boolean create = null;
        while (create == null) {
            synchronized (poolLock) {
                long newCreateCount = createCount.incrementAndGet();
                if (newCreateCount > max) {
                    createCount.decrementAndGet();
                    if (makeObjectCount == 0) {
                        create = Boolean.FALSE;
                    } else {
                        waitOnPoolLock(poolLock, 1);
                    }
                } else {
                    makeObjectCount++;
                    create = Boolean.TRUE;
                }
            }
            if (create == null && max < 0) {
                create = Boolean.FALSE;
            }
        }
        return create;
    }
}
