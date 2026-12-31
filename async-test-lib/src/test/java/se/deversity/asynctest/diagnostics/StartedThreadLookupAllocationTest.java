package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AgentThreadHooks;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.IsolatedJvm;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Finding the run of a thread its body started allocates nothing per event (#2350).
 *
 * <p>Such a thread has no run of its own bound to it, so the run is looked up by thread id, by every hook and twice for each access a
 * shared-instance detector hears. Each lookup boxed the id, 24 bytes. The other allocation tests saw it only in the method orders that
 * left a started thread registered, which read as a test that fails now and then.
 */
@IsolatedJvm("measures allocation, which the classes that ran before it change")
class StartedThreadLookupAllocationTest {

    /** The run the measured thread works for, because a thread of that run starts it. */
    private final AsyncTestContext context = new AsyncTestContext(AsyncTestConfig.builder().build());

    private void assertAllocatesNothing(String what, Runnable call) throws InterruptedException {
        long bytes = RecordPathAllocation.measuredBytes(call, thread -> {
            AsyncTestContext.install(context);
            try {
                AgentThreadHooks.threadStart(thread);
            } finally {
                AsyncTestContext.uninstall();
            }
        });
        assertTrue(bytes < RecordPathAllocation.CEILING, what + " allocated " + bytes + " bytes over "
                + RecordPathAllocation.MEASURED_CALLS + " calls; the thread id is boxed again");
    }

    @Test
    @DisplayName("an access a shared-instance detector hears, which asks for the round twice")
    void theRoundOfAnAccess() throws InterruptedException {
        var detector = new SharedMessageDigestDetector();
        var instance = new Object();

        assertAllocatesNothing("recording an access", () -> {
            assertNotNull(SelfGuard.Scope.current(), "precondition: the round is found by thread id");
            detector.recordAccess(instance, "shared", Thread.currentThread());
        });
    }

    @Test
    @DisplayName("the run a hook asks for")
    void theRunOfAHook() throws InterruptedException {
        assertAllocatesNothing("finding the run",
                () -> assertSame(context, AsyncTestContext.runWorkedFor(), "precondition: the run is found by thread id"));
    }
}
