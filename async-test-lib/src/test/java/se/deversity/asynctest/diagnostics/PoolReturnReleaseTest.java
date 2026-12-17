package se.deversity.asynctest.diagnostics;

import com.example.fakepool.pool2.impl.GenericObjectPool;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AgentPoolHooks;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a pool's own {@code returnObject} does with the object after the woven call site released it
 * (#2141): a factory's {@code passivateObject} writes it there, on the returning thread, before the
 * pool's idle deque offers it to the next borrower, so that write is ordered before the borrower's
 * take. The same write made after {@code returnObject} has returned is not.
 */
class PoolReturnReleaseTest {

    private record Stamped(long thread, HappensBefore.Stamp stamp) {
    }

    /** Runs {@code body} on a fresh thread and returns the stamp it recorded. */
    private static Stamped onThread(java.util.function.Supplier<HappensBefore.Stamp> body) throws InterruptedException {
        AtomicReference<HappensBefore.Stamp> stamp = new AtomicReference<>();
        Thread t = new Thread(() -> stamp.set(body.get()));
        t.start();
        t.join();
        return new Stamped(t.threadId(), stamp.get());
    }

    /** {@return the stamp of an access made by the next borrower, after it took {@code conn}} */
    private static Stamped borrow(Object conn) throws InterruptedException {
        return onThread(() -> {
            HappensBefore.acquire(conn);
            return HappensBefore.current();
        });
    }

    /** As the woven call site does before {@code returnObject}: the pool hook, then the release. */
    private static void giveBack(Object conn, Object pool) {
        AgentPoolHooks.offered(conn, pool);
        HappensBefore.release(conn);
    }

    @Test
    void anAccessInsideThePoolsReturnIsOrderedBeforeTheNextBorrower() throws Exception {
        Object pool = new GenericObjectPool();
        Object conn = new Object();
        Stamped passivated = onThread(() -> {
            giveBack(conn, pool);
            AtomicReference<HappensBefore.Stamp> inside = new AtomicReference<>();
            GenericObjectPool.returnObject(() -> {
                inside.set(HappensBefore.current());
                AgentPoolHooks.accessStamped();
            });
            return inside.get();
        });
        Stamped borrower = borrow(conn);
        assertTrue(HappensBefore.ordered(passivated.thread(), passivated.stamp(), borrower.thread(), borrower.stamp()),
                "the pool's passivate write happens before the deque offers the object, so before the take");
    }

    @Test
    void anAccessAfterTheReturnIsNotOrderedBeforeTheNextBorrower() throws Exception {
        Object pool = new GenericObjectPool();
        Object conn = new Object();
        Stamped after = onThread(() -> {
            giveBack(conn, pool);
            GenericObjectPool.returnObject(() -> { });
            HappensBefore.Stamp stamp = HappensBefore.current();
            AgentPoolHooks.accessStamped();
            return stamp;
        });
        Stamped borrower = borrow(conn);
        assertFalse(HappensBefore.ordered(after.thread(), after.stamp(), borrower.thread(), borrower.stamp()),
                "a write after returnObject returned races the next borrower; it must stay unordered");
    }
}
