package com.example.agentfixture;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * An {@code AtomicInteger} subclass whose subclass overrides {@code intValue} (#2105): {@link #read}
 * calls {@code intValue()} on itself, a call javac names by this class, and on a {@link Scaled}
 * instance the override must run. The weaver cannot see the override from this call site, so it must
 * leave a form a subclass may override alone.
 */
public class OverridingCounter extends AtomicInteger {

    private static final long serialVersionUID = 1L;

    /** {@return the value as {@code intValue} gives it} */
    public int read() {
        return intValue();
    }

    /** A subclass whose {@code intValue} doubles the value. */
    public static final class Scaled extends OverridingCounter {
        private static final long serialVersionUID = 1L;

        @Override
        public int intValue() {
            return get() * 2;
        }

        /** {@return the value as {@code intValue} gives it, a call javac names by this class} */
        public int readHere() {
            return intValue();
        }
    }
}
