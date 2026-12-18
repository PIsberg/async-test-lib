package se.deversity.asynctest.diagnostics;

import com.example.fakepool.pool2.impl.GenericKeyedObjectPool;
import com.example.fakepool.pool2.impl.GenericObjectPool;
import com.example.fakepool.pool2.impl.Pooled.State;
import com.example.fakepool.pool2.impl.SoftReferenceObjectPool;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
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
        assertTrue(PoolLeases.isBack(new GenericObjectPool(), conn), "destroyed: the pool no longer owns it");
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
