package com.example.agentfixture;

import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Reads every element of an atomic array, as Netflix Hollow's {@code HollowSparseIntegerSet} does
 * once over 524,288 buckets (#1848). Woven under {@code fields=true}, each read goes through the
 * agent's hooks.
 */
public final class AtomicArrayScanner {

    private AtomicArrayScanner() {
    }

    /**
     * {@return how many elements are not null}
     *
     * @param array the array to read
     */
    public static int countSet(AtomicReferenceArray<Object> array) {
        int set = 0;
        for (int i = 0; i < array.length(); i++) {
            if (array.get(i) != null) {
                set++;
            }
        }
        return set;
    }

    /**
     * {@return the sum of the elements}
     *
     * @param array the array to read
     */
    public static long sum(AtomicIntegerArray array) {
        long sum = 0;
        for (int i = 0; i < array.length(); i++) {
            sum += array.get(i);
        }
        return sum;
    }
}
