package se.deversity.asynctest;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the woven pool hand-offs and field accesses tell {@code POOLED_OBJECT_USE_AFTER_RETURN}
 * (#2183). The pool is a class named like commons-pool2's, which is what
 * {@code HappensBefore.lendsAsAPool} confirms by.
 */
class AgentPoolHooksTest {

    private final AsyncTestContext run = new AsyncTestContext(AsyncTestConfig.builder()
            .detectAll(false).detectPooledObjectUseAfterReturn(true).build());

    private void inRun(Runnable step) throws InterruptedException {
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread t = new Thread(() -> {
            AsyncTestContext.install(run);
            try {
                step.run();
            } catch (Throwable e) { // NOPMD AvoidCatchingThrowable - handed back to the test thread
                failed.set(e);
            } finally {
                AsyncTestContext.uninstall();
            }
        });
        t.start();
        t.join();
        if (failed.get() != null) {
            throw new AssertionError(failed.get());
        }
    }

    private List<Object> issues() {
        return run.pooledObjectUseAfterReturnDetector.analyze().structuredViolations.stream()
                .map(v -> v.attributes().get("issue"))
                .toList();
    }

    @Test
    void aFieldReadAfterReturningToAConfirmedPoolIsAUseAfterReturn() throws Exception {
        var pool = new com.example.fakepool.pool2.impl.GenericObjectPool();
        Object conn = new Object();
        inRun(() -> {
            AgentPoolHooks.taken(conn, pool);
            AgentPoolHooks.accessed(conn, false, "Conn.rows");
            AgentPoolHooks.offered(conn, pool);
            pool.put(conn, com.example.fakepool.pool2.impl.Pooled.State.IDLE);
            AgentPoolHooks.accessed(conn, false, "Conn.rows");
        });
        assertEquals(List.of("useAfterReturn"), issues());
    }

    @Test
    void aContainerThatIsNoPoolFeedsNothing() throws Exception {
        Object queue = new java.util.ArrayDeque<>();
        Object conn = new Object();
        inRun(() -> {
            AgentPoolHooks.taken(conn, queue);
            AgentPoolHooks.offered(conn, queue);
            AgentPoolHooks.accessed(conn, false, "Conn.rows");
        });
        assertFalse(run.pooledObjectUseAfterReturnDetector.analyze().hasIssues());
    }

    @Test
    void outsideARunNothingIsRecorded() throws Exception {
        Object pool = newPool();
        Object conn = new Object();
        AgentPoolHooks.taken(conn, pool);
        AgentPoolHooks.offered(conn, pool);
        AgentPoolHooks.accessed(conn, false, "Conn.rows");
        assertFalse(run.pooledObjectUseAfterReturnDetector.analyze().hasIssues());
    }

    /** Whose borrow an override's entry belongs to (#2209). */
    @Test
    void anOverrideCountsForTheBorrowThatRanItAndNoOther() {
        Object pool = newPool();
        Object conn = new Object();
        AgentPoolHooks.borrowStarting();
        assertFalse(AgentPoolHooks.lentByAnOverride(conn, pool), "the pool's own method ran");
        AgentPoolHooks.borrowOverridden(pool);
        assertTrue(AgentPoolHooks.lentByAnOverride(conn, pool));
        assertFalse(AgentPoolHooks.lentByAnOverride(conn, newPool()), "another pool's override");
        AgentPoolHooks.borrowStarting();
        assertFalse(AgentPoolHooks.lentByAnOverride(conn, pool),
                "entered before this borrow started, by a call the agent did not weave");
        assertFalse(AgentPoolHooks.lentByAnOverride(conn, null));
    }

    /** An override may have the pool lend through code the agent does not weave, and the pool knows (#2217). */
    @Test
    void whatThePoolHasOnLoanIsNotLentByAnOverride() {
        var pool = new com.example.fakepool.pool2.impl.GenericObjectPool();
        Object conn = new Object();
        AgentPoolHooks.borrowOverridden(pool);
        pool.put(conn, com.example.fakepool.pool2.impl.Pooled.State.ALLOCATED);
        assertFalse(AgentPoolHooks.lentByAnOverride(conn, pool), "the pool lent it");
        pool.put(conn, com.example.fakepool.pool2.impl.Pooled.State.IDLE);
        assertTrue(AgentPoolHooks.lentByAnOverride(conn, pool), "the pool still has it, so the override handed it out");
        var unreadable = new com.example.pool2fixture.shaded.org.apache.commons.pool2.impl.GenericObjectPool();
        AgentPoolHooks.borrowOverridden(unreadable);
        assertFalse(AgentPoolHooks.lentByAnOverride(conn, unreadable), "a pool that cannot say is taken at the call's word");
    }

    /** The count is taken when the override is entered, so a loan from before is not this call's (#2217 review). */
    @Test
    void aLoanMadeBeforeTheOverrideWasEnteredIsNotItsOwn() {
        var pool = new com.example.fakepool.pool2.impl.CountingPool();
        Object conn = new Object();
        pool.lend(conn);
        AgentPoolHooks.borrowOverridden(pool);
        assertTrue(AgentPoolHooks.lentByAnOverride(conn, pool), "on loan, but lent earlier");
        pool.lend(conn);
        assertFalse(AgentPoolHooks.lentByAnOverride(conn, pool), "lent since");
    }

    private static Object newPool() {
        return new com.example.fakepool.pool2.impl.GenericObjectPool();
    }
}
