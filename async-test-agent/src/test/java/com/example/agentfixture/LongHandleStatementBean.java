package com.example.agentfixture;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * The {@code long} {@code VarHandle} read-modify-write forms used as statements (#1494).
 *
 * <p>Called as a statement, a signature-polymorphic {@code VarHandle} method compiles with a
 * {@code void} descriptor, so the weaver's hook returns a {@code long} the call site never wanted
 * and the weaver must drop it. A {@code long} takes two stack slots: one {@code POP} leaves half of
 * it behind, and the class fails verification as it loads. Kept apart from {@link AtomicFlagBean}
 * so a {@code VerifyError} here fails only the tests that load this class.
 */
public class LongHandleStatementBean {

    private volatile long gauge;
    private volatile int lever;

    private volatile Integer boxed;
    private volatile float weight;

    static final VarHandle GAUGE;
    static final VarHandle LEVER;
    static final VarHandle BOXED;
    static final VarHandle WEIGHT;

    static {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            GAUGE = lookup.findVarHandle(LongHandleStatementBean.class, "gauge", long.class);
            LEVER = lookup.findVarHandle(LongHandleStatementBean.class, "lever", int.class);
            BOXED = lookup.findVarHandle(LongHandleStatementBean.class, "boxed", Integer.class);
            WEIGHT = lookup.findVarHandle(LongHandleStatementBean.class, "weight", float.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** Each {@code long} form as a statement, from 0; {@return the field after them, then each step} */
    public String longStatements() {
        StringBuilder trace = new StringBuilder();
        GAUGE.getAndAdd(this, 5L);
        trace.append(gauge);
        GAUGE.getAndAddRelease(this, 2L);
        trace.append(',').append(gauge);
        GAUGE.getAndBitwiseOr(this, 8L);
        trace.append(',').append(gauge);
        GAUGE.getAndBitwiseAnd(this, 12L);
        trace.append(',').append(gauge);
        GAUGE.getAndBitwiseXor(this, 3L);
        trace.append(',').append(gauge);
        GAUGE.getAndSet(this, 1L);
        trace.append(',').append(gauge);
        GAUGE.compareAndExchange(this, 1L, 4L);
        trace.append(',').append(gauge);
        return trace.toString();
    }

    /** Each form given an {@code int}, which a {@code long} field takes as long as nobody asks for the old value. */
    public String longStatementsGivenInts() {
        StringBuilder trace = new StringBuilder();
        GAUGE.getAndAdd(this, 5);
        trace.append(gauge);
        GAUGE.getAndAddRelease(this, 2);
        trace.append(',').append(gauge);
        GAUGE.getAndBitwiseOr(this, 8);
        trace.append(',').append(gauge);
        GAUGE.getAndBitwiseAnd(this, 12);
        trace.append(',').append(gauge);
        GAUGE.getAndBitwiseXor(this, 3);
        trace.append(',').append(gauge);
        GAUGE.getAndSet(this, 1);
        trace.append(',').append(gauge);
        GAUGE.compareAndExchange(this, 1, 4);
        trace.append(',').append(gauge);
        return trace.toString();
    }

    /** An {@code Integer} field that holds none yet, which only a program that asks for the old number can mind. */
    public String statementsOnABoxedInt() {
        BOXED.getAndSet(this, 5);
        int first = boxed;
        boxed = null;
        BOXED.compareAndExchange(this, 5, 6);
        return first + "," + boxed;
    }

    public int readTheMissingInt() {
        boxed = null;
        return (int) BOXED.getAndSet(this, 5);
    }

    public int readTheMissingIntOfAnExchange() {
        boxed = null;
        return (int) BOXED.compareAndExchange(this, 5, 6);
    }

    /** What the JDK refuses: the old value is a {@code long}. */
    public int readALongAsAnInt() {
        return (int) GAUGE.getAndAdd(this, 1);
    }

    /** A swap from 0 to 1 takes a lock where the field is an {@code int}, and nothing here. */
    public String swapsOfFieldsThatAreNoInt() {
        boolean first = WEIGHT.compareAndSet(this, 0, 1);
        boolean second = WEIGHT.compareAndSet(this, 0, 1);
        boxed = 0;
        boolean third = BOXED.compareAndSet(this, 0, 1);
        boxed = null;
        return first + "," + second + "," + third + "," + BOXED.compareAndSet(this, 0, 1);
    }

    /** The same forms on the {@code int} field, the case #658 fixed, as the twin. */
    public String intStatements() {
        StringBuilder trace = new StringBuilder();
        LEVER.getAndAdd(this, 5);
        trace.append(lever);
        LEVER.getAndAddRelease(this, 2);
        trace.append(',').append(lever);
        LEVER.getAndBitwiseOr(this, 8);
        trace.append(',').append(lever);
        LEVER.getAndBitwiseAnd(this, 12);
        trace.append(',').append(lever);
        LEVER.getAndBitwiseXor(this, 3);
        trace.append(',').append(lever);
        LEVER.getAndSet(this, 1);
        trace.append(',').append(lever);
        LEVER.compareAndExchange(this, 1, 4);
        trace.append(',').append(lever);
        return trace.toString();
    }
}
