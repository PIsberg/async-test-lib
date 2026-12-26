package se.deversity.asynctest.example;

import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.example.service.RequestScopedService;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Demonstrates a virtual thread ThreadLocal context leak.
 *
 * <p>The {@link RequestScopedService} stores the current user in a {@code ThreadLocal}
 * but forgets to clear it in the exception path. Under normal unit tests this is
 * invisible; under virtual-thread stress testing it becomes a correctness/security issue.
 *
 * <p><b>Detection:</b> {@code includes = DetectorType.VIRTUAL_THREAD_CONTEXT_LEAKS}, with the set and
 * the remove recorded by the test.
 */
class RequestScopedServiceTest {

    private final RequestScopedService service = new RequestScopedService();

    // =========================================================================
    // @Test: passes — single-threaded execution hides the bug
    // =========================================================================

    /**
     * A plain {@code @Test} appears to work because only one request runs at a time.
     * Even though the ThreadLocal is not always cleared, the JVM garbage-collects
     * it between test runs and there is no cross-request contamination observable.
     */
    @Test
    void processRequest_happyPath_appearsToWorkCorrectly() {
        String result = service.processRequest("alice", "order-123");
        assertEquals("Processed order order-123 for user alice", result);
    }

    @Test
    void processRequest_exceptionPath_singleThreaded() {
        // The exception path skips clearCurrentUser(), but we don't notice
        // under sequential execution because the ThreadLocal doesn't leak visibly.
        assertThrows(RuntimeException.class,
            () -> service.processRequest("bob", ""));
    }

    // =========================================================================
    // @AsyncTest: reveals the ThreadLocal not cleaned up under concurrent load
    // =========================================================================

    /**
     * Every order here is invalid, so every request leaves by the exception path with its user still
     * set. The detector reports each virtual thread that ended that way.
     *
     * <p>Fix: a {@code finally} block in {@link RequestScopedService#processRequest} that calls
     * {@link RequestScopedService#clearCurrentUser()}.
     */
    @Disabled("Remove @Disabled to see the bug reported by VirtualThreadContextLeakDetector")
    @AsyncTest(threads = 10, invocations = 5, useVirtualThreads = true, failOn = FailOn.LOW,
            includes = DetectorType.VIRTUAL_THREAD_CONTEXT_LEAKS)
    void processRequest_exceptionPath_leavesTheUserBehind() {
        handle("");
    }

    /** The success path clears the user, so the same detector has nothing to report. */
    @AsyncTest(threads = 10, invocations = 30, useVirtualThreads = true, timeoutMs = 15000,
            failOn = FailOn.LOW, includes = DetectorType.VIRTUAL_THREAD_CONTEXT_LEAKS)
    void processRequest_happyPath_clearsTheUser() {
        handle("order-123");
    }

    /** One request, recorded: the user is set, and removed only if the service removed it. */
    private void handle(String orderId) {
        Thread request = Thread.currentThread();
        var detector = AsyncTestContext.virtualThreadContextLeakDetector();
        detector.recordThreadLocalSet("CURRENT_USER", request);
        try {
            service.processRequest("user-" + request.threadId(), orderId);
        } catch (RuntimeException failedRequest) {
            // The caller answers with an error and goes on.
        }
        if (service.getCurrentUser() == null) {
            detector.recordThreadLocalRemoved("CURRENT_USER", request);
        }
    }

    /**
     * Demonstrates that virtual thread stress mode runs without deadlocks.
     */
    @AsyncTest(useVirtualThreads = true,
        virtualThreadStressMode = "LOW",
        invocations = 5,
        timeoutMs = 15000,
        includes = DetectorType.DEADLOCKS)
    void processRequest_virtualThreadStressMode() {
        AtomicReference<String> result = new AtomicReference<>();
        String userId = "stress-user-" + Thread.currentThread().threadId();
        assertDoesNotThrow(() ->
            result.set(service.processRequest(userId, "order-stress"))
        );
        assertNotNull(result.get());
    }
}
