package com.example.agentfixture;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;

/**
 * {@link SequenceNumberPoolBean}'s change counters kept in volatile fields and bumped through an
 * {@code AtomicLongFieldUpdater}, an {@code AtomicIntegerFieldUpdater} and an {@code int}
 * {@code VarHandle} (#1654): a lease reads them, a release bumps them on every path. The admits are
 * the #1249 shape the rule keeps, where the read decides the update.
 */
public class UpdatedSequenceNumberBean {

    private static final int LIMIT = 1_000_000;
    private static final AtomicLongFieldUpdater<UpdatedSequenceNumberBean> SEQ =
            AtomicLongFieldUpdater.newUpdater(UpdatedSequenceNumberBean.class, "seq");
    private static final AtomicIntegerFieldUpdater<UpdatedSequenceNumberBean> RELEASES =
            AtomicIntegerFieldUpdater.newUpdater(UpdatedSequenceNumberBean.class, "releases");
    private static final VarHandle BUMPS;

    static {
        try {
            BUMPS = MethodHandles.lookup().findVarHandle(UpdatedSequenceNumberBean.class, "bumps", int.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private volatile long seq;
    private volatile int releases;
    private volatile int bumps;
    private volatile int admitted;

    private static final AtomicIntegerFieldUpdater<UpdatedSequenceNumberBean> ADMITTED =
            AtomicIntegerFieldUpdater.newUpdater(UpdatedSequenceNumberBean.class, "admitted");

    public boolean lease() {
        long seen = SEQ.get(this);
        int releasesSeen = RELEASES.get(this);
        int bumpsSeen = (int) BUMPS.getVolatile(this);
        return seen != SEQ.get(this) || releasesSeen != RELEASES.get(this) || bumpsSeen != (int) BUMPS.getVolatile(this);
    }

    public void release() {
        SEQ.incrementAndGet(this);
        RELEASES.getAndIncrement(this);
        BUMPS.getAndAdd(this, 1);
    }

    public boolean admit() {
        if (ADMITTED.get(this) < LIMIT) {
            ADMITTED.incrementAndGet(this);
            return true;
        }
        return false;
    }

    public boolean admitThroughTheHandle() {
        if ((int) BUMPS.getVolatile(this) < LIMIT) {
            int previous = (int) BUMPS.getAndAdd(this, 1);
            return previous >= 0;
        }
        return false;
    }
}
