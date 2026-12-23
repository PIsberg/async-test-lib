package com.example.agentfixture;

/**
 * A counter with {@code AtomicInteger}'s method names that is not one (#2105): the weaver resolves a
 * call's owner through the type pool and must leave a class outside {@code AtomicInteger}'s
 * hierarchy alone, or the hook would be handed an object that is no {@code AtomicInteger}.
 */
public final class LookalikeCounter {

    private int value;

    /** {@return the value before this call's increment, which counts by ten} */
    public int getAndIncrement() {
        int before = value;
        value += 10;
        return before;
    }

    /** {@return what {@link #getAndIncrement} returns, through a call javac names by this class} */
    public int bump() {
        return getAndIncrement();
    }
}
