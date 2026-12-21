package se.deversity.asynctest.foreign;

import se.deversity.asynctest.AsyncTestContext;


import java.util.concurrent.Callable;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Callbacks declared in another package than {@code AgentIoHooksForwardingTest}, so the woven
 * dispatch hooks treat them as alien code when that test calls them under a lock (#2184).
 */
public final class ForeignCallbacks {

    /** The lock {@link #lockingRunnable()} takes, its own and not the caller's. */
    public static final Object OWN_LOCK = new Object();

    private ForeignCallbacks() {
    }

    public static Runnable lockingRunnable() {
        return () -> {
            synchronized (OWN_LOCK) {
                AsyncTestContext.holdingLock(OWN_LOCK).close();
            }
        };
    }

    /** A task class of this package that takes its own lock, run as a FutureTask (#2206 review). */
    public static java.util.concurrent.FutureTask<Object> lockingTask() {
        return new java.util.concurrent.FutureTask<>(lockingRunnable(), null) { };
    }

    public static Callable<Object> callable() {
        return () -> "called";
    }

    public static Supplier<Object> supplier() {
        return () -> "supplied";
    }

    public static Consumer<Object> consumer(StringBuilder into) {
        return into::append;
    }

    public static BiConsumer<Object, Object> biConsumer(StringBuilder into) {
        return (a, b) -> into.append(a).append(b);
    }

    public static Function<Object, Object> function() {
        return value -> value + "!";
    }

    public static BiFunction<Object, Object, Object> biFunction() {
        return (a, b) -> a + "+" + b;
    }

    public static Predicate<Object> predicate() {
        return "yes"::equals;
    }

    public static BiPredicate<Object, Object> biPredicate() {
        return Object::equals;
    }
}
