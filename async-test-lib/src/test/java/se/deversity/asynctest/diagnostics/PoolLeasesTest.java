package se.deversity.asynctest.diagnostics;

import com.example.fakepool.pool2.impl.GenericKeyedObjectPool;
import com.example.fakepool.pool2.impl.GenericObjectPool;
import com.example.fakepool.pool2.impl.Pooled.State;
import com.example.fakepool.pool2.impl.SoftReferenceObjectPool;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.PoolLeases.Answer;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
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

    /** The fakes here count no loans, as the soft reference pool does not, so the table decides (#2217). */
    @Test
    void aPoolThatDoesNotCountItsLoansIsReadFromItsTable() {
        var keyed = new GenericKeyedObjectPool();
        keyed.put("k", conn, State.ALLOCATED);
        assertEquals(-1, PoolLeases.loansMade(keyed), "it does not say");
        assertTrue(PoolLeases.mayHaveLent(keyed, conn, -1), "on loan");
        keyed.put("k", conn, State.IDLE);
        assertFalse(PoolLeases.mayHaveLent(keyed, conn, -1), "back");
        var soft = new SoftReferenceObjectPool();
        assertFalse(PoolLeases.mayHaveLent(soft, conn, -1), "never owned");
        soft.put(conn, State.ALLOCATED);
        assertTrue(PoolLeases.mayHaveLent(soft, conn, -1), "on loan");
    }

    /** On loan is not enough: an override may hand one loan to every caller (#2217 review). */
    @Test
    void aPoolThatMadeNoLoanMeanwhileLentNothing() {
        var pool = new CountingPool(conn);
        pool.loans = 1;
        assertFalse(PoolLeases.mayHaveLent(pool, conn, 1), "on loan since before the call");
        pool.loans = 2;
        assertTrue(PoolLeases.mayHaveLent(pool, conn, 1), "a loan was made, and the object is on loan");
        assertFalse(PoolLeases.mayHaveLent(pool, new Object(), 1), "made, but not of this object");
    }

    /** Counts its loans as commons-pool2's generic pools do. */
    public static final class CountingPool {
        private final java.util.Map<Integer, com.example.fakepool.pool2.impl.Pooled> allObjects;
        private long loans;

        CountingPool(Object lent) {
            allObjects = java.util.Map.of(1, new GenericObjectPool().put(lent, State.ALLOCATED));
        }

        /** @return how many loans it has made */
        public long getBorrowedCount() {
            return loans;
        }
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
