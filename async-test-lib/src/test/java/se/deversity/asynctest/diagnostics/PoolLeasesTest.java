package se.deversity.asynctest.diagnostics;

import com.example.fakepool.pool2.impl.GenericKeyedObjectPool;
import com.example.fakepool.pool2.impl.GenericObjectPool;
import com.example.fakepool.pool2.impl.Pooled.State;
import com.example.fakepool.pool2.impl.SoftReferenceObjectPool;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@link PoolLeases} reads out of each pool it knows (#2207 review). The fakes keep the private
 * tables commons-pool2 2.5 to 2.13 keep, under the same names.
 */
class PoolLeasesTest {

    private final Object conn = new Object();

    @Test
    void aGenericPoolSaysWhetherAnObjectIsOut() {
        var pool = new GenericObjectPool();
        pool.put(new Object(), State.IDLE);
        pool.put(conn, State.ALLOCATED);
        assertFalse(PoolLeases.isBack(pool, conn), "on loan");
        pool.put(conn, State.IDLE);
        assertTrue(PoolLeases.isBack(pool, conn), "idle");
        pool.put(conn, State.EVICTION);
        assertTrue(PoolLeases.isBack(pool, conn), "with the evictor, so with no borrower");
        pool.put(conn, State.INVALID);
        assertFalse(PoolLeases.isBack(pool, conn), "destroyed: no next borrower can get it");
        assertFalse(PoolLeases.isBack(new GenericObjectPool(), conn), "the pool no longer owns it");
    }

    @Test
    void thePoolsOwnStateIsReadUnderAWrapperOfTheUsers() {
        var pool = new GenericObjectPool();
        pool.putReporting(conn, State.ALLOCATED);
        assertFalse(PoolLeases.isBack(pool, conn), "the subclass's own field says IDLE; the pool's says lent");
        pool.putReporting(conn, State.IDLE);
        assertTrue(PoolLeases.isBack(pool, conn), "idle");
    }

    @Test
    void theWrappersMonitorIsNotTaken() throws InterruptedException {
        var pool = new GenericObjectPool();
        Object wrapper = pool.put(conn, State.IDLE);
        var held = new CountDownLatch(1);
        var asked = new CountDownLatch(1);
        Thread returning = new Thread(() -> {
            synchronized (wrapper) { // commons-pool2 2.13's returnObject, inside its factory's callbacks
                held.countDown();
                try {
                    asked.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        returning.start();
        try {
            held.await();
            assertTrue(assertTimeoutPreemptively(Duration.ofSeconds(10), () -> PoolLeases.isBack(pool, conn)),
                    "a caller holding a lock the callback wants would deadlock with it");
        } finally {
            asked.countDown();
            returning.join();
        }
    }

    @Test
    void aKeyedPoolIsSearchedInEveryKey() {
        var pool = new GenericKeyedObjectPool();
        pool.put("a", new Object(), State.IDLE);
        pool.put("b", conn, State.ALLOCATED);
        assertFalse(PoolLeases.isBack(pool, conn), "on loan under the second key");
        pool.put("b", conn, State.IDLE);
        assertTrue(PoolLeases.isBack(pool, conn), "idle");
    }

    @Test
    void aSoftReferencePoolIsReadFromItsList() {
        var pool = new SoftReferenceObjectPool();
        pool.put(conn, State.ALLOCATED);
        assertFalse(PoolLeases.isBack(pool, conn), "on loan");
        pool.put(conn, State.IDLE);
        assertTrue(PoolLeases.isBack(pool, conn), "idle");
    }

    @Test
    void aPoolThatCannotBeAskedConfirmsNothing() {
        assertFalse(PoolLeases.isBack(null, conn), "collected");
        assertFalse(PoolLeases.isBack(new Object(), conn), "no pool");
        assertFalse(PoolLeases.isBack(
                new com.example.pool2fixture.shaded.org.apache.commons.pool2.impl.GenericObjectPool(), conn),
                "a pool without the table");
    }
}
