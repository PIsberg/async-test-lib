package com.example.agentfixture;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.atomic.AtomicMarkableReference;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;
import java.util.concurrent.atomic.AtomicStampedReference;

/**
 * One thread writes a plain field and says so in an atomic; another claims it with a compare-and-set that expects
 * just that, and updates the field. Nothing else reads the atomic, so the won swap is the only edge there is.
 */
public class ClaimBean {

    /** The plain field both threads update. */
    public static final class Box {
        int value;
    }

    /** The atomic, and the call that claims it. */
    public enum Form {
        BOOLEAN, BOOLEAN_WEAK, INTEGER, INTEGER_WEAK, LONG, LONG_WEAK, INTEGER_ARRAY, INTEGER_ARRAY_WEAK,
        LONG_ARRAY, LONG_ARRAY_WEAK, INTEGER_UPDATER, LONG_UPDATER, INT_HANDLE, INT_HANDLE_WEAK, LONG_HANDLE,
        LONG_HANDLE_WEAK, REFERENCE, REFERENCE_WEAK, REFERENCE_ARRAY, REFERENCE_ARRAY_WEAK, REFERENCE_UPDATER,
        REFERENCE_HANDLE, REFERENCE_HANDLE_WEAK, STATIC_HANDLE, ELEMENT_HANDLE, STAMPED, STAMPED_WEAK, MARKABLE,
        MARKABLE_WEAK
    }

    private enum State {
        NEW, READY, TAKEN
    }

    private static final AtomicIntegerFieldUpdater<ClaimBean> INTS =
            AtomicIntegerFieldUpdater.newUpdater(ClaimBean.class, "count");
    private static final AtomicLongFieldUpdater<ClaimBean> LONGS =
            AtomicLongFieldUpdater.newUpdater(ClaimBean.class, "tally");
    private static final AtomicReferenceFieldUpdater<ClaimBean, State> STATES =
            AtomicReferenceFieldUpdater.newUpdater(ClaimBean.class, State.class, "state");
    private static final VarHandle INT;
    private static final VarHandle LONG;
    private static final VarHandle STATE;
    private static final VarHandle SHARED;
    private static final VarHandle ELEMENT = MethodHandles.arrayElementVarHandle(State[].class);

    static {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            INT = lookup.findVarHandle(ClaimBean.class, "count", int.class);
            LONG = lookup.findVarHandle(ClaimBean.class, "tally", long.class);
            STATE = lookup.findVarHandle(ClaimBean.class, "state", State.class);
            SHARED = lookup.findStaticVarHandle(ClaimBean.class, "shared", State.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static volatile State shared = State.NEW;

    private final Box box = new Box();
    private final AtomicBoolean flag = new AtomicBoolean();
    private final AtomicInteger integer = new AtomicInteger();
    private final AtomicLong along = new AtomicLong();
    private final AtomicIntegerArray integers = new AtomicIntegerArray(2);
    private final AtomicLongArray longs = new AtomicLongArray(2);
    private final AtomicReference<State> reference = new AtomicReference<>(State.NEW);
    private final AtomicReferenceArray<State> references = new AtomicReferenceArray<>(2);
    private final AtomicStampedReference<State> stamped = new AtomicStampedReference<>(State.NEW, 0);
    private final AtomicMarkableReference<State> marked = new AtomicMarkableReference<>(State.NEW, false);
    private final State[] states = new State[2];
    volatile int count;
    volatile long tally;
    volatile State state = State.NEW;

    private void say(Form form) {
        switch (form) {
            case BOOLEAN, BOOLEAN_WEAK -> flag.set(true);
            case INTEGER, INTEGER_WEAK -> integer.set(1);
            case LONG, LONG_WEAK -> along.set(1);
            case INTEGER_ARRAY, INTEGER_ARRAY_WEAK -> integers.set(1, 1);
            case LONG_ARRAY, LONG_ARRAY_WEAK -> longs.set(1, 1);
            case INTEGER_UPDATER, INT_HANDLE, INT_HANDLE_WEAK -> count = 1;
            case LONG_UPDATER, LONG_HANDLE, LONG_HANDLE_WEAK -> tally = 1;
            case REFERENCE, REFERENCE_WEAK -> reference.set(State.READY);
            case REFERENCE_ARRAY, REFERENCE_ARRAY_WEAK -> references.set(1, State.READY);
            case REFERENCE_UPDATER, REFERENCE_HANDLE, REFERENCE_HANDLE_WEAK -> state = State.READY;
            case STATIC_HANDLE -> SHARED.setVolatile(State.READY);
            case ELEMENT_HANDLE -> ELEMENT.setVolatile(states, 1, State.READY);
            case STAMPED, STAMPED_WEAK -> stamped.set(State.READY, 1);
            case MARKABLE, MARKABLE_WEAK -> marked.set(State.READY, true);
        }
    }

    private boolean claim(Form form) {
        return switch (form) {
            case BOOLEAN -> flag.compareAndSet(true, false);
            case BOOLEAN_WEAK -> flag.weakCompareAndSetVolatile(true, false);
            case INTEGER -> integer.compareAndSet(1, 2);
            case INTEGER_WEAK -> integer.weakCompareAndSetVolatile(1, 2);
            case LONG -> along.compareAndSet(1, 2);
            case LONG_WEAK -> along.weakCompareAndSetVolatile(1, 2);
            case INTEGER_ARRAY -> integers.compareAndSet(1, 1, 2);
            case INTEGER_ARRAY_WEAK -> integers.weakCompareAndSetVolatile(1, 1, 2);
            case LONG_ARRAY -> longs.compareAndSet(1, 1, 2);
            case LONG_ARRAY_WEAK -> longs.weakCompareAndSetVolatile(1, 1, 2);
            case INTEGER_UPDATER -> INTS.compareAndSet(this, 1, 2);
            case LONG_UPDATER -> LONGS.compareAndSet(this, 1, 2);
            case INT_HANDLE -> INT.compareAndSet(this, 1, 2);
            case INT_HANDLE_WEAK -> INT.weakCompareAndSet(this, 1, 2);
            case LONG_HANDLE -> LONG.compareAndSet(this, 1L, 2L);
            case LONG_HANDLE_WEAK -> LONG.weakCompareAndSet(this, 1L, 2L);
            case REFERENCE -> reference.compareAndSet(State.READY, State.TAKEN);
            case REFERENCE_WEAK -> reference.weakCompareAndSetVolatile(State.READY, State.TAKEN);
            case REFERENCE_ARRAY -> references.compareAndSet(1, State.READY, State.TAKEN);
            case REFERENCE_ARRAY_WEAK -> references.weakCompareAndSetVolatile(1, State.READY, State.TAKEN);
            case REFERENCE_UPDATER -> STATES.compareAndSet(this, State.READY, State.TAKEN);
            case REFERENCE_HANDLE -> STATE.compareAndSet(this, State.READY, State.TAKEN);
            case REFERENCE_HANDLE_WEAK -> STATE.weakCompareAndSet(this, State.READY, State.TAKEN);
            case STATIC_HANDLE -> SHARED.compareAndSet(State.READY, State.TAKEN);
            case ELEMENT_HANDLE -> ELEMENT.compareAndSet(states, 1, State.READY, State.TAKEN);
            case STAMPED -> stamped.compareAndSet(State.READY, State.TAKEN, 1, 2);
            case STAMPED_WEAK -> stamped.weakCompareAndSet(State.READY, State.TAKEN, 1, 2);
            case MARKABLE -> marked.compareAndSet(State.READY, State.TAKEN, true, false);
            case MARKABLE_WEAK -> marked.weakCompareAndSet(State.READY, State.TAKEN, true, false);
        };
    }

    /** The other thread writes and then says so; this one updates what it claimed. */
    public int updateOnceClaimed(Form form) throws InterruptedException {
        shared = State.NEW;
        Thread writer = new Thread(() -> {
            box.value = 1;
            say(form);
        });
        writer.start();
        while (!claim(form)) {
            Thread.onSpinWait();
        }
        int updated = ++box.value;
        writer.join();
        return updated;
    }

    /** The other thread says so first and writes afterwards, which the claim does not order. */
    public int updateWhatWasSaidTooEarly(Form form, Runnable waitUntilWritten, Runnable wrote)
            throws InterruptedException {
        shared = State.NEW;
        Thread writer = new Thread(() -> {
            say(form);
            box.value = 1;
            wrote.run();
        });
        writer.start();
        while (!claim(form)) {
            Thread.onSpinWait();
        }
        waitUntilWritten.run();
        int updated = ++box.value;
        writer.join();
        return updated;
    }

    /** The other thread updates outside the spinlock it takes, this one inside: nothing says it comes first. */
    public int updateOutsideTheLock(boolean asBoolean, Runnable waitUntilReleased, Runnable released)
            throws InterruptedException {
        Thread writer = new Thread(() -> {
            box.value = 1;
            lock(asBoolean);
            unlock(asBoolean);
            released.run();
        });
        writer.start();
        waitUntilReleased.run();
        lock(asBoolean);
        int updated = ++box.value;
        unlock(asBoolean);
        writer.join();
        return updated;
    }

    private void lock(boolean asBoolean) {
        while (!(asBoolean ? flag.compareAndSet(false, true) : integer.compareAndSet(0, 1))) {
            Thread.onSpinWait();
        }
    }

    private void unlock(boolean asBoolean) {
        if (asBoolean) {
            flag.set(false);
        } else {
            integer.set(0);
        }
    }
}
