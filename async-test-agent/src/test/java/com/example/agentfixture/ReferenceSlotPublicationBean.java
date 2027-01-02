package com.example.agentfixture;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

/**
 * A plain update published through a reference slot that is not an {@code AtomicReference}, for
 * #741's last item: an {@code AtomicReferenceFieldUpdater}, an {@code AtomicReferenceArray}, a
 * {@code VarHandle} on an instance field and one on an array element.
 *
 * <p>Each {@code publishThroughX} updates {@code data} and then stores a token into the slot.
 * Each {@code bumpAfterX} reads the slot with an acquiring read and, when it returned the token,
 * updates {@code data}: ordered after the writer. {@link #bumpWithoutReading} updates it with no
 * read of any slot: not ordered.
 *
 * <p>The one-sided swaps (#1336): a {@code ...Release} one publishes what it stores and acquires
 * nothing, a {@code ...Acquire} one acquires what it read and publishes nothing.
 */
public class ReferenceSlotPublicationBean {

    private static final AtomicReferenceFieldUpdater<ReferenceSlotPublicationBean, Object> SLOT =
            AtomicReferenceFieldUpdater.newUpdater(ReferenceSlotPublicationBean.class, Object.class, "slot");

    private static final VarHandle HANDLE;
    private static final VarHandle COMMON;
    private static final VarHandle BOXED;
    private static final VarHandle ELEMENTS = MethodHandles.arrayElementVarHandle(Object[].class);

    static {
        try {
            HANDLE = MethodHandles.lookup().findVarHandle(ReferenceSlotPublicationBean.class, "handled", Object.class);
            BOXED = MethodHandles.lookup().findVarHandle(ReferenceSlotPublicationBean.class, "boxed", Integer.class);
            COMMON = MethodHandles.lookup().findStaticVarHandle(ReferenceSlotPublicationBean.class, "common", Object.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"}) // so that it can be given what its field does not hold
    private static final AtomicReferenceFieldUpdater<Object, Object> TYPED = (AtomicReferenceFieldUpdater)
            AtomicReferenceFieldUpdater.newUpdater(ReferenceSlotPublicationBean.class, Integer.class, "typed");

    private volatile Integer typed = 1;

    /** What becomes of a swap that expects something else than the field holds. */
    public String swapsThatLose(Object expected, Object update) {
        try {
            return TYPED.compareAndSet(this, expected, update) + " " + typed;
        } catch (ClassCastException e) {
            return "refused " + typed;
        }
    }

    public int data;

    private volatile Object slot;

    private volatile Object handled;

    private static volatile Object common;

    private volatile Integer boxed = 1;

    private final AtomicReferenceArray<Object> array = new AtomicReferenceArray<>(4);

    private final Object[] elements = new Object[4];

    public void publishThroughUpdater() {
        data = data + 1;
        SLOT.set(this, "token");
    }

    public int bumpAfterUpdater() {
        return SLOT.get(this) == null ? -1 : bump();
    }

    public void publishThroughArray() {
        data = data + 1;
        array.set(2, "token");
    }

    public int bumpAfterArray() {
        return array.get(2) == null ? -1 : bump();
    }

    public void publishThroughHandle() {
        data = data + 1;
        HANDLE.setRelease(this, (Object) "token");
    }

    public int bumpAfterHandle() {
        Object token = (Object) HANDLE.getAcquire(this);
        return token == null ? -1 : bump();
    }

    public void publishThroughElementHandle() {
        data = data + 1;
        ELEMENTS.setVolatile(elements, 1, (Object) "token");
    }

    public int bumpAfterElementHandle() {
        Object token = (Object) ELEMENTS.getVolatile(elements, 1);
        return token == null ? -1 : bump();
    }

    private final AtomicReference<Object> reference = new AtomicReference<>();

    public void publishThroughReleaseSwap() {
        data = data + 1;
        while (!reference.weakCompareAndSetRelease(null, "token")) {
            Thread.onSpinWait();
        }
    }

    public int bumpAfterReference() {
        return reference.get() == null ? -1 : bump();
    }

    public void publishThroughArrayReleaseExchange() {
        data = data + 1;
        array.compareAndExchangeRelease(2, null, "token");
    }

    public void publishThroughHandleReleaseExchange() {
        data = data + 1;
        Object witness = (Object) HANDLE.compareAndExchangeRelease(this, (Object) null, (Object) "token");
        if (witness != null) {
            throw new IllegalStateException("the slot was not empty");
        }
    }

    /** How the token is stored by a call whose answer nobody looks at, which compiles to one that returns nothing. */
    public enum Ignored {
        FIELD_GET_AND_SET, FIELD_EXCHANGE, FIELD_RELEASE_EXCHANGE, ELEMENT_GET_AND_SET, ELEMENT_EXCHANGE,
        STATIC_GET_AND_SET, STATIC_EXCHANGE, BOXED_GET_AND_SET, BOXED_EXCHANGE, FIELD_RELEASE_GET_AND_SET, ELEMENT_RELEASE_GET_AND_SET,
        STATIC_RELEASE_GET_AND_SET, BOXED_RELEASE_GET_AND_SET
    }

    public void publishIgnoringTheAnswer(Ignored how) {
        COMMON.setVolatile((Object) null);
        data = data + 1;
        switch (how) {
            case FIELD_GET_AND_SET -> HANDLE.getAndSet(this, "token");
            case FIELD_EXCHANGE -> HANDLE.compareAndExchange(this, null, "token");
            case FIELD_RELEASE_EXCHANGE -> HANDLE.compareAndExchangeRelease(this, null, "token");
            case ELEMENT_GET_AND_SET -> ELEMENTS.getAndSet(elements, 1, "token");
            case ELEMENT_EXCHANGE -> ELEMENTS.compareAndExchange(elements, 1, null, "token");
            case STATIC_GET_AND_SET -> COMMON.getAndSet("token");
            case STATIC_EXCHANGE -> COMMON.compareAndExchange(null, "token");
            case BOXED_GET_AND_SET -> BOXED.getAndSet(this, 7);
            case BOXED_EXCHANGE -> BOXED.compareAndExchange(this, 1, 7);
            case FIELD_RELEASE_GET_AND_SET -> HANDLE.getAndSetRelease(this, "token");
            case ELEMENT_RELEASE_GET_AND_SET -> ELEMENTS.getAndSetRelease(elements, 1, "token");
            case STATIC_RELEASE_GET_AND_SET -> COMMON.getAndSetRelease("token");
            case BOXED_RELEASE_GET_AND_SET -> BOXED.getAndSetRelease(this, 7);
        }
    }

    public int bumpAfter(Ignored how) {
        Object token = switch (how) {
            case FIELD_GET_AND_SET, FIELD_EXCHANGE, FIELD_RELEASE_EXCHANGE, FIELD_RELEASE_GET_AND_SET -> (Object) HANDLE.getVolatile(this);
            case ELEMENT_GET_AND_SET, ELEMENT_EXCHANGE, ELEMENT_RELEASE_GET_AND_SET -> (Object) ELEMENTS.getVolatile(elements, 1);
            case STATIC_GET_AND_SET, STATIC_EXCHANGE, STATIC_RELEASE_GET_AND_SET -> (Object) COMMON.getVolatile();
            case BOXED_GET_AND_SET, BOXED_EXCHANGE, BOXED_RELEASE_GET_AND_SET -> (int) BOXED.getVolatile(this) == 7 ? "token" : null;
        };
        return token == null ? -1 : bump();
    }

    public void publishThroughABoxedInt() {
        data = data + 1;
        if ((int) BOXED.getAndSet(this, 7) != 1) {
            throw new IllegalStateException("the slot did not hold 1");
        }
    }

    public int bumpAfterABoxedInt() {
        return (int) BOXED.getVolatile(this) == 7 ? bump() : -1;
    }

    /** Stores the token with an acquire swap, which publishes nothing: a bump after it races. */
    public void publishThroughArrayAcquireExchange() {
        data = data + 1;
        array.compareAndExchangeAcquire(2, null, "token");
    }

    /** Takes the token with an acquire swap, which read it: ordered after the writer. */
    public int bumpAfterWonAcquireExchange() {
        return array.compareAndExchangeAcquire(2, "token", "taken") == "token" ? bump() : -1;
    }

    /** Loses an acquire swap to the token, whose witness read it: ordered after the writer. */
    public int bumpAfterLostAcquireExchange() {
        return array.compareAndExchangeAcquire(2, "something else", "taken") == "token" ? bump() : -1;
    }

    /** Takes the token with a release swap, which acquires nothing: a bump after it races. */
    public int bumpAfterReleaseExchange() {
        return array.compareAndExchangeRelease(2, "token", "taken") == "token" ? bump() : -1;
    }

    /** Loses a release swap to the token, whose witness acquires nothing: a bump after it races. */
    public int bumpAfterLostReleaseExchange() {
        return array.compareAndExchangeRelease(2, "something else", "taken") == "token" ? bump() : -1;
    }

    /** Replaces the slot's null with a call that only acquires, and so publishes nothing (#2296). */
    public void publishThroughAnAcquiringGetAndSet() {
        data = data + 1;
        if ((Object) HANDLE.getAndSetAcquire(this, (Object) "token") != null) {
            throw new IllegalStateException("the slot was not empty");
        }
    }

    /** Takes the token with a call that only releases, and so reads nothing. */
    public int bumpAfterAReleasingGetAndSet() {
        Object token = (Object) HANDLE.getAndSetRelease(this, (Object) "taken");
        return token == null ? -1 : bump();
    }

    public int bumpWithoutReading() {
        return bump();
    }

    private int bump() {
        data = data + 1;
        return data;
    }
}
