package se.deversity.asynctest.diagnostics;

import com.example.fakepool.pool2.impl.GenericKeyedObjectPool;
import com.example.fakepool.pool2.impl.GenericObjectPool;
import com.example.fakepool.pool2.impl.Pooled.State;
import com.example.fakepool.pool2.impl.SoftReferenceObjectPool;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.PoolLeases.Answer;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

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
        assertSame(Answer.NOT_BACK, PoolLeases.ask(pool, conn), "on loan");
        pool.put(conn, State.IDLE);
        assertSame(Answer.BACK, PoolLeases.ask(pool, conn), "idle");
        pool.put(conn, State.EVICTION);
        assertSame(Answer.BACK, PoolLeases.ask(pool, conn), "with the evictor, so with no borrower");
        pool.put(conn, State.INVALID);
        assertSame(Answer.NOT_BACK, PoolLeases.ask(pool, conn), "destroyed: no next borrower can get it");
        assertSame(Answer.NOT_BACK, PoolLeases.ask(new GenericObjectPool(), conn), "the pool no longer owns it");
    }

    @Test
    void thePoolsOwnStateIsReadUnderAWrapperOfTheUsers() {
        var pool = new GenericObjectPool();
        pool.putReporting(conn, State.ALLOCATED);
        assertSame(Answer.NOT_BACK, PoolLeases.ask(pool, conn), "the subclass's own field says IDLE; the pool's says lent");
        pool.putReporting(conn, State.IDLE);
        assertSame(Answer.BACK, PoolLeases.ask(pool, conn), "idle");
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
            assertSame(Answer.BACK, assertTimeoutPreemptively(Duration.ofSeconds(10), () -> PoolLeases.ask(pool, conn)),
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
        assertSame(Answer.NOT_BACK, PoolLeases.ask(pool, conn), "on loan under the second key");
        pool.put("b", conn, State.IDLE);
        assertSame(Answer.BACK, PoolLeases.ask(pool, conn), "idle");
    }

    @Test
    void aSoftReferencePoolIsReadFromItsList() {
        var pool = new SoftReferenceObjectPool();
        pool.put(conn, State.ALLOCATED);
        assertSame(Answer.NOT_BACK, PoolLeases.ask(pool, conn), "on loan");
        pool.put(conn, State.IDLE);
        assertSame(Answer.BACK, PoolLeases.ask(pool, conn), "idle");
    }

    @Test
    void aPoolThatCannotBeAskedConfirmsNothing() {
        assertSame(Answer.NOT_BACK, PoolLeases.ask(null, conn), "collected");
        assertSame(Answer.NOT_BACK, PoolLeases.ask(new Object(), conn), "no pool");
        assertSame(Answer.UNREADABLE, PoolLeases.ask(
                new com.example.pool2fixture.shaded.org.apache.commons.pool2.impl.GenericObjectPool(), conn),
                "a pool without the table");
    }
}
