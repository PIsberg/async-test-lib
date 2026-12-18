package se.deversity.asynctest;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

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
        Object pool = newPool();
        Object conn = new Object();
        inRun(() -> {
            AgentPoolHooks.taken(conn, pool);
            AgentPoolHooks.accessed(conn, false, "Conn.rows");
            AgentPoolHooks.offered(conn, pool);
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

    /** Woven into user code, so no argument may make it throw (#2208). */
    @Test
    void aCallbackEntryNobodyBorrowedThroughIsHarmless() throws Exception {
        AgentPoolHooks.offered(new Object(), newPool()); // past the early exit
        inRun(() -> {
            AgentPoolHooks.callbackEntered(null);
            AgentPoolHooks.callbackEntered(new Object());
        });
        assertFalse(run.pooledObjectUseAfterReturnDetector.analyze().hasIssues());
    }

    private static Object newPool() {
        return new com.example.fakepool.pool2.impl.GenericObjectPool();
    }
}
