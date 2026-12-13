package com.example.agentfixture;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * An {@code AtomicInteger} subclass whose own {@code intValue} must run (#2105): the weaver
 * substitutes the atomic calls a subclass inherits, and must leave an override alone, here and in
 * {@link Sub}, which inherits it. {@code intValue} is one of the few substituted forms that is not
 * {@code final} in {@code AtomicInteger}.
 */
public class OverridingCounter extends AtomicInteger {

    private static final long serialVersionUID = 1L;

    /** How often the override ran. */
    public final AtomicInteger overridden = new AtomicInteger();

    @Override
    public int intValue() {
        overridden.incrementAndGet();
        return super.intValue();
    }

    /** {@return the value, read through the override} */
    public int read() {
        return intValue();
    }

    /** A subclass that inherits the override: a call named by it must reach the override too. */
    public static final class Sub extends OverridingCounter {
        private static final long serialVersionUID = 1L;

        /** {@return the value, read by a call javac names by {@code Sub}} */
        public static int readThrough(Sub counter) {
            return counter.intValue();
        }
    }
}
