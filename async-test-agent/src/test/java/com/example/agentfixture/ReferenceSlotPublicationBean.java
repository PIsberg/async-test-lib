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
    private static final VarHandle ELEMENTS = MethodHandles.arrayElementVarHandle(Object[].class);

    static {
        try {
            HANDLE = MethodHandles.lookup().findVarHandle(ReferenceSlotPublicationBean.class, "handled", Object.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    public int data;

    private volatile Object slot;

    private volatile Object handled;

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

    public int bumpWithoutReading() {
        return bump();
    }

    private int bump() {
        data = data + 1;
        return data;
    }
}
