package com.example.agentfixture;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * A plain field that one thread updates before it stores a number or a flag through a {@code VarHandle}, and another
 * after it read that, by what the handle reaches and how the program spells the two calls (#1317).
 */
public class HandleNumbersBean {

    private static final VarHandle READY;
    private static final VarHandle STATE;
    private static final VarHandle SMALL;
    private static final VarHandle WEIGHT;
    private static final VarHandle SHARED;
    private static final VarHandle SLOTS = MethodHandles.arrayElementVarHandle(int[].class);
    private static final VarHandle IN_BYTES = MethodHandles.byteBufferViewVarHandle(int[].class, ByteOrder.nativeOrder());

    static {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            READY = lookup.findVarHandle(HandleNumbersBean.class, "ready", boolean.class);
            STATE = lookup.findVarHandle(HandleNumbersBean.class, "state", int.class);
            SMALL = lookup.findVarHandle(HandleNumbersBean.class, "small", byte.class);
            WEIGHT = lookup.findVarHandle(HandleNumbersBean.class, "weight", double.class);
            SHARED = lookup.findStaticVarHandle(HandleNumbersBean.class, "shared", int.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static volatile int shared;

    public int data;

    private volatile boolean ready;
    private volatile int state;
    private volatile byte small;
    private volatile double weight;
    private final int[] slots = new int[2];
    private final ByteBuffer bytes = ByteBuffer.allocateDirect(16);

    /** What stores, and what then reads. */
    public enum Spelling {
        A_FLAG, A_FLAG_THE_READER_READS_DIRECTLY, A_FLAG_THE_WRITER_SETS_DIRECTLY, A_FLAG_SWAPPED_BY_BOTH, A_FLAG_EXCHANGED,
        A_BYTE, A_DOUBLE, AN_INT_GIVEN_TO_A_DOUBLE, AN_INT_ADDED_TO_A_DOUBLE, AN_ELEMENT, AN_ELEMENT_ADDED_TO, A_STATIC_FIELD,
        A_STATIC_FIELD_THE_READER_READS_DIRECTLY, AN_INTEGER_FOR_AN_INT, IN_A_BUFFER, SWAPPED_IN_A_BUFFER
    }

    public HandleNumbersBean() {
        shared = 0;
    }

    public void publish(Spelling how) {
        data = data + 1;
        switch (how) {
            case A_FLAG, A_FLAG_THE_READER_READS_DIRECTLY -> READY.setRelease(this, true);
            case A_FLAG_THE_WRITER_SETS_DIRECTLY -> ready = true;
            case A_FLAG_SWAPPED_BY_BOTH -> expect(READY.compareAndSet(this, false, true));
            case A_FLAG_EXCHANGED -> expect(!(boolean) READY.getAndSet(this, true));
            case A_BYTE -> SMALL.setVolatile(this, (byte) 5);
            case A_DOUBLE -> WEIGHT.setVolatile(this, 5.0);
            case AN_INT_GIVEN_TO_A_DOUBLE -> WEIGHT.setVolatile(this, 5);
            case AN_INT_ADDED_TO_A_DOUBLE -> WEIGHT.getAndAdd(this, 5);
            case AN_ELEMENT -> SLOTS.setRelease(slots, 1, 5);
            case AN_ELEMENT_ADDED_TO -> expect((int) SLOTS.getAndAdd(slots, 1, 5) == 0);
            case A_STATIC_FIELD, A_STATIC_FIELD_THE_READER_READS_DIRECTLY -> SHARED.setRelease(5);
            case AN_INTEGER_FOR_AN_INT -> STATE.setRelease(this, Integer.valueOf(5));
            case IN_A_BUFFER -> IN_BYTES.setRelease(bytes, 8, 5); // as a ring shared with another process is written (#2296)
            case SWAPPED_IN_A_BUFFER -> expect(IN_BYTES.compareAndSet(bytes, 8, 0, 5));
        }
    }

    /** Stores without publishing, where the call can be spelled that way. */
    public void publishNothing(Spelling how) {
        data = data + 1;
        switch (how) {
            case A_FLAG, A_FLAG_THE_READER_READS_DIRECTLY, A_FLAG_THE_WRITER_SETS_DIRECTLY, A_FLAG_SWAPPED_BY_BOTH ->
                    READY.setOpaque(this, true);
            case A_FLAG_EXCHANGED -> expect(!(boolean) READY.getAndSetAcquire(this, true));
            case A_BYTE -> SMALL.set(this, (byte) 5);
            case A_DOUBLE, AN_INT_GIVEN_TO_A_DOUBLE -> WEIGHT.setOpaque(this, 5.0);
            case AN_INT_ADDED_TO_A_DOUBLE -> WEIGHT.getAndAddAcquire(this, 5);
            case AN_ELEMENT -> SLOTS.setOpaque(slots, 1, 5);
            case AN_ELEMENT_ADDED_TO -> expect((int) SLOTS.getAndAddAcquire(slots, 1, 5) == 0);
            case A_STATIC_FIELD, A_STATIC_FIELD_THE_READER_READS_DIRECTLY -> SHARED.set(5);
            case AN_INTEGER_FOR_AN_INT -> STATE.setOpaque(this, Integer.valueOf(5));
            case IN_A_BUFFER, SWAPPED_IN_A_BUFFER -> IN_BYTES.setOpaque(bytes, 8, 5);
        }
    }

    /** {@return the updated field, or -1 when what was stored is not there} */
    public int bumpAfter(Spelling how) {
        boolean seen = switch (how) {
            case A_FLAG, A_FLAG_THE_WRITER_SETS_DIRECTLY -> (boolean) READY.getAcquire(this);
            case A_FLAG_THE_READER_READS_DIRECTLY -> ready;
            case A_FLAG_SWAPPED_BY_BOTH -> READY.compareAndSet(this, true, false);
            case A_FLAG_EXCHANGED -> (boolean) READY.compareAndExchange(this, true, false);
            case A_BYTE -> (byte) SMALL.getVolatile(this) == 5;
            case A_DOUBLE, AN_INT_GIVEN_TO_A_DOUBLE, AN_INT_ADDED_TO_A_DOUBLE -> (double) WEIGHT.getAcquire(this) == 5;
            case AN_ELEMENT, AN_ELEMENT_ADDED_TO -> (int) SLOTS.getVolatile(slots, 1) == 5;
            case A_STATIC_FIELD -> (int) SHARED.getAcquire() == 5;
            case A_STATIC_FIELD_THE_READER_READS_DIRECTLY -> shared == 5;
            case AN_INTEGER_FOR_AN_INT -> (Integer) STATE.getAcquire(this) == 5;
            case IN_A_BUFFER, SWAPPED_IN_A_BUFFER -> (int) IN_BYTES.getAcquire(bytes, 8) == 5;
        };
        if (!seen) {
            return -1;
        }
        data = data + 1;
        return data;
    }

    private static void expect(boolean held) {
        if (!held) {
            throw new IllegalStateException("another value than the one stored first");
        }
    }
}
