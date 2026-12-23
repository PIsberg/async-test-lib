package se.deversity.asynctest.diagnostics;

import com.example.fakepool.pool2.PooledObject;
import com.example.fakepool.pool2.impl.GenericObjectPool;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the hook at the entry of a pool factory's {@code activateObject} orders (#2208): everything
 * the last borrower did before returning the object, when the pool's {@code borrowObject} made the
 * call and the argument is its wrapper, and nothing otherwise. The hook runs in user code, so no
 * argument may make it throw; every case here would fail on an exception.
 */
class PoolCallbackEntryTest {

    private final Object pooled = new Object();

    /** The wrapper's interface reached through a superclass, as {@code PooledSoftReference} reaches it. */
    private static class Wrapper implements PooledObject {
        private final Object object;

        Wrapper(Object object) {
            this.object = object;
        }

        @Override
        public Object getObject() {
            return object;
        }
    }

    private static final class SubclassedWrapper extends Wrapper {
        SubclassedWrapper(Object object) {
            super(object);
        }
    }

    @Test
    void aCallbackCalledByBorrowObjectIsOrderedAfterTheLastBorrower() throws Exception {
        assertTrue(orderedAfterTheReturn(GenericObjectPool::borrowObject, new Wrapper(pooled)));
    }

    @Test
    void theWrapperIsKnownThroughItsSuperclassToo() throws Exception {
        assertTrue(orderedAfterTheReturn(GenericObjectPool::borrowObject, new SubclassedWrapper(pooled)));
    }

    @Test
    void aCallbackCalledByAnotherMethodOfThePoolIsNot() throws Exception {
        assertFalse(orderedAfterTheReturn(GenericObjectPool::evict, new Wrapper(pooled)),
                "the evictor activates an object nobody borrowed");
    }

    @Test
    void aBorrowObjectOfAnotherClassIsNot() throws Exception {
        assertFalse(orderedAfterTheReturn(PoolCallbackEntryTest::borrowObject, new Wrapper(pooled)),
                "a hand-rolled pool may lend with no lock");
    }

    @Test
    void anArgumentThatNamesNoPooledObjectAddsNothing() throws Exception {
        assertFalse(orderedAfterTheReturn(GenericObjectPool::borrowObject, null));
        assertFalse(orderedAfterTheReturn(GenericObjectPool::borrowObject, pooled), "not a wrapper");
        assertFalse(orderedAfterTheReturn(GenericObjectPool::borrowObject, new Wrapper(null)));
        PooledObject failing = () -> {
            throw new IllegalStateException("a wrapper that fails to answer");
        };
        assertFalse(orderedAfterTheReturn(GenericObjectPool::borrowObject, failing));
    }

    /** A pool's method by name only: this class is none of the three trusted pools. */
    private static void borrowObject(Runnable activate) {
        activate.run();
    }

    /**
     * One thread returns {@code pooled} to a confirmed pool; another enters a factory callback with
     * {@code wrapper}, called by {@code caller}.
     *
     * @return whether what the first did is ordered before what the second does in the callback
     */
    private boolean orderedAfterTheReturn(Consumer<Runnable> caller, Object wrapper) throws Exception {
        Moment returning = onThread(out -> {
            out.set(Moment.now());
            TelemetryRegistry.ownershipOffered(pooled, new GenericObjectPool());
        });
        // The lambda's body stands in for the woven factory method, so the pool calls it directly:
        // the hook first, then the factory's own accesses.
        Moment activating = onThread(out -> caller.accept(() -> {
            TelemetryRegistry.poolCallbackEntered(wrapper);
            out.set(Moment.now());
        }));
        return HappensBefore.ordered(returning.thread(), returning.stamp(), activating.thread(), activating.stamp());
    }

    /** A thread's id and its clock at one moment. */
    private record Moment(long thread, HappensBefore.Stamp stamp) {
        static Moment now() {
            return new Moment(Thread.currentThread().threadId(), HappensBefore.current());
        }
    }

    private static Moment onThread(Consumer<AtomicReference<Moment>> body) throws InterruptedException {
        AtomicReference<Moment> out = new AtomicReference<>();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread t = new Thread(() -> body.accept(out));
        t.setUncaughtExceptionHandler((thread, e) -> failed.set(e));
        t.start();
        t.join();
        if (failed.get() != null) {
            throw new AssertionError("the hook threw into the callback", failed.get());
        }
        return out.get();
    }
}
