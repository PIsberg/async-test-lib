package com.example.agentfixture;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * What a program does with the answer of a call that stores through a {@code VarHandle} or an atomic reference: javac
 * compiles the call to whatever the program makes of it, an {@code Object}, a wider number, or nothing at all.
 */
public class HandleAnswersBean {

    private static final VarHandle NUMBER;
    private static final VarHandle TOTAL;
    private static final VarHandle BOXED;
    private static final VarHandle BOXED_TOTAL;
    private static final VarHandle ANY;
    private static final VarHandle LIVE;
    private static final VarHandle COMMON;
    private static final VarHandle ELEMENTS = MethodHandles.arrayElementVarHandle(Buffer[].class);
    private static final AtomicReferenceFieldUpdater<HandleAnswersBean, Buffer> UPDATER =
            AtomicReferenceFieldUpdater.newUpdater(HandleAnswersBean.class, Buffer.class, "live");

    static {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            NUMBER = lookup.findVarHandle(HandleAnswersBean.class, "number", int.class);
            TOTAL = lookup.findVarHandle(HandleAnswersBean.class, "total", long.class);
            BOXED = lookup.findVarHandle(HandleAnswersBean.class, "boxed", Integer.class);
            BOXED_TOTAL = lookup.findVarHandle(HandleAnswersBean.class, "boxedTotal", Long.class);
            ANY = lookup.findVarHandle(HandleAnswersBean.class, "any", Object.class);
            LIVE = lookup.findVarHandle(HandleAnswersBean.class, "live", Buffer.class);
            COMMON = lookup.findStaticVarHandle(HandleAnswersBean.class, "common", Buffer.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    public int data;

    private volatile int number;
    private volatile long total;
    private volatile Integer boxed = 0;
    private volatile Long boxedTotal = 0L;
    private volatile Object any = 0;

    /** A call that stores 7 where 0 was, by what the program makes of its answer. */
    public enum Count {
        IN_A_LAMBDA, AS_AN_OBJECT, AS_AN_INTEGER, AS_A_LONG, AN_EXCHANGE_IN_A_LAMBDA, AN_EXCHANGE_AS_A_LONG,
        A_LONG_IN_A_LAMBDA, A_LONG_AS_AN_OBJECT, A_LONG_GIVEN_AN_INT, A_LONG_EXCHANGE_GIVEN_INTS, A_LONG_GIVEN_AN_INT_IN_A_LAMBDA
    }

    public void publish(Count how) {
        data = data + 1;
        Object old = 0;
        switch (how) {
            case IN_A_LAMBDA -> run(() -> NUMBER.getAndAdd(this, 7));
            case AS_AN_OBJECT -> old = NUMBER.getAndSet(this, 7);
            case AS_AN_INTEGER -> old = (Integer) NUMBER.getAndBitwiseOr(this, 7);
            case AS_A_LONG -> old = (int) (long) NUMBER.getAndAdd(this, 7);
            case AN_EXCHANGE_IN_A_LAMBDA -> run(() -> NUMBER.compareAndExchange(this, 0, 7));
            case AN_EXCHANGE_AS_A_LONG -> old = (int) (long) NUMBER.compareAndExchange(this, 0, 7);
            case A_LONG_IN_A_LAMBDA -> run(() -> TOTAL.getAndAdd(this, 7L));
            case A_LONG_AS_AN_OBJECT -> old = ((Long) TOTAL.getAndSet(this, 7L)).intValue();
            case A_LONG_GIVEN_AN_INT -> old = (int) (long) TOTAL.getAndAdd(this, 7);
            case A_LONG_EXCHANGE_GIVEN_INTS -> old = (int) (long) TOTAL.compareAndExchange(this, 0, 7);
            case A_LONG_GIVEN_AN_INT_IN_A_LAMBDA -> run(() -> TOTAL.getAndAdd(this, 7));
        }
        if (!old.equals(0)) {
            throw new IllegalStateException(how + " found " + old);
        }
    }

    public int bumpAfterCount() {
        return number + total == 7 ? bump() : -1;
    }

    /** How a program stores 7 into a field of a boxed type that holds 0. */
    public enum BoxedStore {
        DIRECT, SET_VOLATILE, SET_RELEASE, COMPARE_AND_SET, WEAK_COMPARE_AND_SET, WEAK_COMPARE_AND_SET_RELEASE, GET_AND_SET,
        GET_AND_SET_RELEASE, GET_AND_SET_IGNORED, EXCHANGE, EXCHANGE_RELEASE, EXCHANGE_IGNORED
    }

    /** How it reads what is there. */
    public enum BoxedRead {
        DIRECT, GET_VOLATILE, GET_ACQUIRE, GET_AND_SET, GET_AND_SET_ACQUIRE, GET_AND_SET_IGNORED, LOST_COMPARE_AND_SET,
        WON_COMPARE_AND_SET, EXCHANGE, EXCHANGE_ACQUIRE, EXCHANGE_IGNORED
    }

    /** Which field: an {@code Integer}, a {@code Long}, or an {@code Object} that holds an {@code Integer}. */
    public enum Field { INTEGER, LONG, OBJECT }

    public void publish(Field field, BoxedStore how) {
        data = data + 1;
        if (field == Field.LONG) {
            switch (how) {
                case DIRECT -> boxedTotal = 7L;
                case SET_VOLATILE -> BOXED_TOTAL.setVolatile(this, 7L);
                case SET_RELEASE -> BOXED_TOTAL.setRelease(this, 7L);
                case COMPARE_AND_SET -> expect(BOXED_TOTAL.compareAndSet(this, 0L, 7L));
                case WEAK_COMPARE_AND_SET -> {
                    while (!BOXED_TOTAL.weakCompareAndSet(this, 0L, 7L)) {
                        Thread.onSpinWait();
                    }
                }
                case WEAK_COMPARE_AND_SET_RELEASE -> {
                    while (!BOXED_TOTAL.weakCompareAndSetRelease(this, 0L, 7L)) {
                        Thread.onSpinWait();
                    }
                }
                case GET_AND_SET -> expect((long) BOXED_TOTAL.getAndSet(this, 7L) == 0);
                case GET_AND_SET_RELEASE -> expect((long) BOXED_TOTAL.getAndSetRelease(this, 7L) == 0);
                case GET_AND_SET_IGNORED -> BOXED_TOTAL.getAndSet(this, 7L);
                case EXCHANGE -> expect((long) BOXED_TOTAL.compareAndExchange(this, 0L, 7L) == 0);
                case EXCHANGE_RELEASE -> expect((long) BOXED_TOTAL.compareAndExchangeRelease(this, 0L, 7L) == 0);
                case EXCHANGE_IGNORED -> BOXED_TOTAL.compareAndExchange(this, 0L, 7L);
            }
            return;
        }
        VarHandle handle = field == Field.INTEGER ? BOXED : ANY;
        switch (how) {
            case DIRECT -> {
                if (field == Field.INTEGER) {
                    boxed = 7;
                } else {
                    any = 7;
                }
            }
            case SET_VOLATILE -> handle.setVolatile(this, 7);
            case SET_RELEASE -> handle.setRelease(this, 7);
            case COMPARE_AND_SET -> expect(handle.compareAndSet(this, 0, 7));
            case WEAK_COMPARE_AND_SET -> {
                while (!handle.weakCompareAndSet(this, 0, 7)) {
                    Thread.onSpinWait();
                }
            }
            case WEAK_COMPARE_AND_SET_RELEASE -> {
                while (!handle.weakCompareAndSetRelease(this, 0, 7)) {
                    Thread.onSpinWait();
                }
            }
            case GET_AND_SET -> expect((int) handle.getAndSet(this, 7) == 0);
            case GET_AND_SET_RELEASE -> expect((int) handle.getAndSetRelease(this, 7) == 0);
            case GET_AND_SET_IGNORED -> handle.getAndSet(this, 7);
            case EXCHANGE -> expect((int) handle.compareAndExchange(this, 0, 7) == 0);
            case EXCHANGE_RELEASE -> expect((int) handle.compareAndExchangeRelease(this, 0, 7) == 0);
            case EXCHANGE_IGNORED -> handle.compareAndExchange(this, 0, 7);
        }
    }

    public int bumpAfter(Field field, BoxedRead how) {
        boolean seen;
        if (field == Field.LONG) {
            seen = switch (how) {
                case DIRECT -> boxedTotal == 7;
                case GET_VOLATILE -> (long) BOXED_TOTAL.getVolatile(this) == 7;
                case GET_ACQUIRE -> (long) BOXED_TOTAL.getAcquire(this) == 7;
                case GET_AND_SET -> (long) BOXED_TOTAL.getAndSet(this, 8L) == 7;
                case GET_AND_SET_ACQUIRE -> (long) BOXED_TOTAL.getAndSetAcquire(this, 8L) == 7;
                case GET_AND_SET_IGNORED -> {
                    BOXED_TOTAL.getAndSet(this, 8L);
                    yield true;
                }
                case LOST_COMPARE_AND_SET -> !BOXED_TOTAL.compareAndSet(this, 9L, 8L);
                case WON_COMPARE_AND_SET -> BOXED_TOTAL.compareAndSet(this, 7L, 8L);
                case EXCHANGE -> (long) BOXED_TOTAL.compareAndExchange(this, 9L, 8L) == 7;
                case EXCHANGE_ACQUIRE -> (long) BOXED_TOTAL.compareAndExchangeAcquire(this, 7L, 8L) == 7;
                case EXCHANGE_IGNORED -> {
                    BOXED_TOTAL.compareAndExchange(this, 9L, 8L);
                    yield true;
                }
            };
        } else {
            VarHandle handle = field == Field.INTEGER ? BOXED : ANY;
            seen = switch (how) {
                case DIRECT -> (field == Field.INTEGER ? boxed : any).equals(7);
                case GET_VOLATILE -> (int) handle.getVolatile(this) == 7;
                case GET_ACQUIRE -> (int) handle.getAcquire(this) == 7;
                case GET_AND_SET -> (int) handle.getAndSet(this, 8) == 7;
                case GET_AND_SET_ACQUIRE -> (int) handle.getAndSetAcquire(this, 8) == 7;
                case GET_AND_SET_IGNORED -> {
                    handle.getAndSet(this, 8);
                    yield true;
                }
                case LOST_COMPARE_AND_SET -> !handle.compareAndSet(this, 9, 8);
                case WON_COMPARE_AND_SET -> handle.compareAndSet(this, 7, 8);
                case EXCHANGE -> (int) handle.compareAndExchange(this, 9, 8) == 7;
                case EXCHANGE_ACQUIRE -> (int) handle.compareAndExchangeAcquire(this, 7, 8) == 7;
                case EXCHANGE_IGNORED -> {
                    handle.compareAndExchange(this, 9, 8);
                    yield true;
                }
            };
        }
        return seen ? bump() : -1;
    }

    public void publishNothingWithAnAcquiringSwap() {
        data = data + 1;
        expect((int) BOXED.getAndSetAcquire(this, 7) == 0);
    }

    public int bumpAfterAReleasingSwap() {
        return (int) BOXED.getAndSetRelease(this, 8) == 7 ? bump() : -1;
    }

    /** Something two threads write that hold it. */
    public static final class Buffer {
        int count;
    }

    private static volatile Buffer common;

    private final Buffer first = new Buffer();
    private volatile Buffer live = first;
    private final AtomicReference<Buffer> reference = new AtomicReference<>(first);
    private final AtomicReferenceArray<Buffer> array = new AtomicReferenceArray<>(new Buffer[] {first});
    private final Buffer[] elements = {first};

    /** What holds the buffer a program replaces, and what it does with the answer. */
    public enum Replacing {
        A_REFERENCE, A_REFERENCE_IN_A_LAMBDA, A_REFERENCE_BY_ITS_METHOD, AN_UPDATED_FIELD, AN_ARRAY_ELEMENT, A_FIELD, A_FIELD_IN_A_LAMBDA,
        A_STATIC_FIELD, AN_ELEMENT, A_FIELD_ACQUIRING, A_STATIC_FIELD_ACQUIRING, AN_ELEMENT_ACQUIRING
    }

    /** Holds the buffer as a thread does that read it before it was replaced. */
    public void writeToTheOneInUse() {
        first.count = first.count + 1;
    }

    /** Replaces the buffer and goes on with the old one, which it knew before and which was not handed to it. */
    public int replaceAndWriteToTheOld(Replacing what) {
        common = first;
        switch (what) {
            case A_REFERENCE -> reference.getAndSet(new Buffer());
            case A_REFERENCE_IN_A_LAMBDA -> run(() -> reference.getAndSet(new Buffer()));
            case A_REFERENCE_BY_ITS_METHOD -> give(new Buffer(), reference::getAndSet);
            case AN_UPDATED_FIELD -> UPDATER.getAndSet(this, new Buffer());
            case AN_ARRAY_ELEMENT -> array.getAndSet(0, new Buffer());
            case A_FIELD -> LIVE.getAndSet(this, new Buffer());
            case A_FIELD_IN_A_LAMBDA -> run(() -> LIVE.getAndSet(this, new Buffer()));
            case A_STATIC_FIELD -> COMMON.getAndSet(new Buffer());
            case AN_ELEMENT -> ELEMENTS.getAndSet(elements, 0, new Buffer());
            case A_FIELD_ACQUIRING -> LIVE.getAndSetAcquire(this, new Buffer());
            case A_STATIC_FIELD_ACQUIRING -> COMMON.getAndSetAcquire(new Buffer());
            case AN_ELEMENT_ACQUIRING -> ELEMENTS.getAndSetAcquire(elements, 0, new Buffer());
        }
        first.count = first.count + 1;
        return first.count;
    }

    /** Takes the buffer out, which makes it this thread's. */
    public int takeAndWriteToIt(Replacing what) {
        common = first;
        Buffer taken = switch (what) {
            case A_REFERENCE, A_REFERENCE_IN_A_LAMBDA -> reference.getAndSet(new Buffer());
            case A_REFERENCE_BY_ITS_METHOD -> exchange(new Buffer(), reference::getAndSet);
            case AN_UPDATED_FIELD -> UPDATER.getAndSet(this, new Buffer());
            case AN_ARRAY_ELEMENT -> array.getAndSet(0, new Buffer());
            case A_FIELD, A_FIELD_IN_A_LAMBDA -> (Buffer) LIVE.getAndSet(this, new Buffer());
            case A_STATIC_FIELD -> (Buffer) COMMON.getAndSet(new Buffer());
            case AN_ELEMENT -> (Buffer) ELEMENTS.getAndSet(elements, 0, new Buffer());
            case A_FIELD_ACQUIRING -> (Buffer) LIVE.getAndSetAcquire(this, new Buffer());
            case A_STATIC_FIELD_ACQUIRING -> (Buffer) COMMON.getAndSetAcquire(new Buffer());
            case AN_ELEMENT_ACQUIRING -> (Buffer) ELEMENTS.getAndSetAcquire(elements, 0, new Buffer());
        };
        taken.count = taken.count + 1;
        return taken.count;
    }

    /** Updates, and stores a buffer with a volatile write. */
    public void publishABuffer(Replacing where) {
        data = data + 1;
        Buffer made = new Buffer();
        switch (where) {
            case A_REFERENCE, A_REFERENCE_IN_A_LAMBDA, A_REFERENCE_BY_ITS_METHOD -> reference.set(made);
            case AN_UPDATED_FIELD, A_FIELD, A_FIELD_IN_A_LAMBDA, A_FIELD_ACQUIRING -> live = made;
            case AN_ARRAY_ELEMENT -> array.set(0, made);
            case A_STATIC_FIELD, A_STATIC_FIELD_ACQUIRING -> COMMON.setVolatile(made);
            case AN_ELEMENT, AN_ELEMENT_ACQUIRING -> ELEMENTS.setVolatile(elements, 0, made);
        }
    }

    /** Empties what holds the buffer: with nothing in it there is nothing a taker is handed. */
    public void publishNoBuffer(Replacing where) {
        data = data + 1;
        switch (where) {
            case A_REFERENCE, A_REFERENCE_IN_A_LAMBDA, A_REFERENCE_BY_ITS_METHOD -> reference.set(null);
            case AN_UPDATED_FIELD, A_FIELD, A_FIELD_IN_A_LAMBDA, A_FIELD_ACQUIRING -> live = null;
            case AN_ARRAY_ELEMENT -> array.set(0, null);
            case A_STATIC_FIELD, A_STATIC_FIELD_ACQUIRING -> COMMON.setVolatile((Buffer) null);
            case AN_ELEMENT, AN_ELEMENT_ACQUIRING -> ELEMENTS.setVolatile(elements, 0, null);
        }
    }

    /** Takes out what is there, which reads it as a {@code get} does, and updates. */
    public int bumpAfterTaking(Replacing where) {
        Buffer mine = new Buffer();
        Buffer taken = switch (where) {
            case A_REFERENCE, A_REFERENCE_IN_A_LAMBDA -> reference.getAndSet(mine);
            case A_REFERENCE_BY_ITS_METHOD -> exchange(mine, reference::getAndSet);
            case AN_UPDATED_FIELD -> UPDATER.getAndSet(this, mine);
            case AN_ARRAY_ELEMENT -> array.getAndSet(0, mine);
            case A_FIELD, A_FIELD_IN_A_LAMBDA -> (Buffer) LIVE.getAndSet(this, mine);
            case A_STATIC_FIELD -> (Buffer) COMMON.getAndSet(mine);
            case AN_ELEMENT -> (Buffer) ELEMENTS.getAndSet(elements, 0, mine);
            case A_FIELD_ACQUIRING -> (Buffer) LIVE.getAndSetAcquire(this, mine);
            case A_STATIC_FIELD_ACQUIRING -> (Buffer) COMMON.getAndSetAcquire(mine);
            case AN_ELEMENT_ACQUIRING -> (Buffer) ELEMENTS.getAndSetAcquire(elements, 0, mine);
        };
        return taken == first ? -1 : bump();
    }

    /** Replaces what is there without a look at it, which reads it all the same. */
    public int bumpAfterReplacing(Replacing where) {
        switch (where) {
            case A_REFERENCE -> reference.getAndSet(first);
            case A_REFERENCE_IN_A_LAMBDA -> run(() -> reference.getAndSet(first));
            case A_REFERENCE_BY_ITS_METHOD -> give(first, reference::getAndSet);
            case AN_UPDATED_FIELD -> UPDATER.getAndSet(this, first);
            case AN_ARRAY_ELEMENT -> array.getAndSet(0, first);
            case A_FIELD -> LIVE.getAndSet(this, first);
            case A_FIELD_IN_A_LAMBDA -> run(() -> LIVE.getAndSet(this, first));
            case A_STATIC_FIELD -> COMMON.getAndSet(first);
            case AN_ELEMENT -> ELEMENTS.getAndSet(elements, 0, first);
            case A_FIELD_ACQUIRING -> LIVE.getAndSetAcquire(this, first);
            case A_STATIC_FIELD_ACQUIRING -> COMMON.getAndSetAcquire(first);
            case AN_ELEMENT_ACQUIRING -> ELEMENTS.getAndSetAcquire(elements, 0, first);
        }
        return bump();
    }

    private int bump() {
        data = data + 1;
        return data;
    }

    private static void run(Runnable call) {
        call.run();
    }

    private static void give(Buffer fresh, Consumer<Buffer> to) {
        to.accept(fresh);
    }

    private static Buffer exchange(Buffer fresh, UnaryOperator<Buffer> with) {
        return with.apply(fresh);
    }

    private static final VarHandle ONE_MORE = findVarHandle(HandleAnswersBean.class, "level", int.class);

    private volatile int level;

    /** Not the JDK's method of that name: the field holds one more than the program gives and gets through this one. */
    private static VarHandle findVarHandle(Class<?> owner, String name, Class<?> type) {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            MethodType oneToOne = MethodType.methodType(int.class, int.class);
            // Preview API on JDK 21, which javac refuses and reflection does not.
            return (VarHandle) MethodHandles.class.getMethod("filterValue", VarHandle.class, MethodHandle.class, MethodHandle.class)
                    .invoke(null, lookup.findVarHandle(owner, name, type), lookup.findStatic(HandleAnswersBean.class, "oneMore", oneToOne),
                            lookup.findStatic(HandleAnswersBean.class, "oneLess", oneToOne));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static int oneMore(int number) {
        return number + 1;
    }

    private static int oneLess(int number) {
        return number - 1;
    }

    /** Swaps and adds through a handle that converts, by what each call answered and what the field held in the end. */
    public String useAConvertingHandle() {
        level = 1;
        boolean won = ONE_MORE.compareAndSet(this, 0, 5);
        int witness = (int) ONE_MORE.compareAndExchange(this, 5, 6);
        int seen = (int) ONE_MORE.getAndAdd(this, 2);
        return won + " " + witness + " " + seen + " " + level;
    }

    private static void expect(boolean held) {
        if (!held) {
            throw new IllegalStateException("another value than the one stored first");
        }
    }
}
