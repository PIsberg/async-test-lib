package com.example.agentfixture;

import java.util.concurrent.atomic.AtomicMarkableReference;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.AtomicStampedReference;

/** Counters and states in atomic references, swapped by value and by the object that was read (#2332). */
public final class TicketSales {

    private final AtomicReference<Integer> sold = new AtomicReference<>(1000);
    private final AtomicReferenceArray<String> states = new AtomicReferenceArray<>(new String[] {"open".concat("")});
    private final AtomicStampedReference<Long> total = new AtomicStampedReference<>(1000L, 0);
    private final AtomicMarkableReference<Long> limit = new AtomicMarkableReference<>(1000L, false);

    /** The bug: the number is boxed again for the call. {@return whether it was sold} */
    public boolean sellByValue() {
        int seen = sold.get();
        return sold.compareAndSet(seen, seen + 1);
    }

    /** The same with text that came from somewhere. {@return whether it was closed} */
    public boolean closeByValue(String wanted) {
        return states.compareAndSet(0, new StringBuilder(wanted).toString(), "closed");
    }

    /** The same with a stamp, and with a mark. {@return whether one of them was swapped} */
    public boolean addByValue() {
        long seen = total.getReference();
        long most = limit.getReference();
        return total.compareAndSet(seen, seen + 1, 0, 0) || limit.compareAndSet(most, most + 1, false, false);
    }

    /** The object that was read. Whoever loses to an equal number reads again. */
    public void renumber() {
        Integer seen;
        do {
            seen = sold.get();
        } while (!sold.compareAndSet(seen, Integer.valueOf(seen.intValue())));
    }

    /** The loop the JDK runs. */
    public void renumberByFunction() {
        sold.updateAndGet(seen -> Integer.valueOf(seen.intValue()));
    }

    /** A swap that loses because the value is another one. {@return whether it was sold} */
    public boolean sellTheFirst() {
        return sold.compareAndSet(0, 1);
    }
}
