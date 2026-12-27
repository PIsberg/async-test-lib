package se.deversity.asynctest.example;

import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import java.util.HashMap;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Demonstrates the MdcContextLeakDetector (Phase 12).
 *
 * THE BUG: A request handler sets MDC keys (requestId, userId) for
 * structured logging but never clears them. When a pooled thread
 * processes the next request, the stale MDC entries are still present —
 * request B's log lines show request A's requestId.
 *
 * WHY @Test PASSES: Single-threaded execution processes each "request"
 * sequentially and the test only checks the immediate result, not the
 * thread's MDC state afterward.
 *
 * WHY @AsyncTest DETECTS THE BUG: The detector compares MDC
 * snapshots before and after each task execution and reports keys that
 * were added but not removed.
 */
class MdcContextLeakTest {

    /** Simulates an MDC context (plain Map, no SLF4J dependency). */
    static final ThreadLocal<Map<String, String>> MDC_STORE =
            ThreadLocal.withInitial(HashMap::new);

    static class RequestHandler {
        String handle(String requestId, String userId) {
            // Buggy: sets MDC but never clears it
            MDC_STORE.get().put("requestId", requestId);
            MDC_STORE.get().put("userId", userId);
            return "processed:" + requestId;
        }

        String handleFixed(String requestId, String userId) {
            MDC_STORE.get().put("requestId", requestId);
            MDC_STORE.get().put("userId", userId);
            try {
                return "processed:" + requestId;
            } finally {
                MDC_STORE.get().remove("requestId"); // Fix
                MDC_STORE.get().remove("userId");    // Fix
            }
        }
    }

    // =========================================================================
    // Part 1: @Test — passes, gives false confidence
    // =========================================================================

    @Test
    void part1_requestHandled_singleThread() {
        RequestHandler handler = new RequestHandler();
        String result = handler.handle("req-001", "user-42");
        assertEquals("processed:req-001", result);
        // @Test doesn't check what MDC state the thread leaves behind
    }

    // =========================================================================
    // Part 2: @AsyncTest, where the detector reports the bug
    // =========================================================================

    /**
     * Each worker handles one request per round. The keys the handler leaves in the MDC are still there
     * when the round ends, and the next request on that thread inherits them.
     */
    @Disabled("Remove @Disabled to see the bug reported by MdcContextLeakDetector")
    @AsyncTest(threads = 4, invocations = 3, failOn = FailOn.LOW,
            includes = DetectorType.MDC_CONTEXT_LEAK)
    void part2_detectsMdcLeak() {
        Thread worker = Thread.currentThread();
        var detector = AsyncTestContext.mdcContextLeakDetector();
        detector.recordTaskStart(worker, MDC_STORE.get());
        new RequestHandler().handle("req-001", "user-42");
        detector.recordTaskEnd(worker, MDC_STORE.get());
    }

    // =========================================================================
    // Part 3: Fixed — clears MDC in finally block
    // =========================================================================

    @Test
    void part3_fixed_mdcClearedAfterRequest() {
        RequestHandler handler = new RequestHandler();
        MDC_STORE.get().clear(); // start from a known-empty state regardless of prior tests
        Map<String, String> before = new HashMap<>(MDC_STORE.get());
        handler.handleFixed("req-002", "user-99");
        assertEquals(before, MDC_STORE.get(),
                "MDC should be identical to pre-task state after fixed handler");
    }

    /** The same run on the fixed code, with the same detector listening: no finding. */
    @AsyncTest(threads = 4, invocations = 3, failOn = FailOn.LOW,
            includes = DetectorType.MDC_CONTEXT_LEAK)
    void part3_fixed_mdcClearedAfterRequest_concurrent() {
        Thread worker = Thread.currentThread();
        var detector = AsyncTestContext.mdcContextLeakDetector();
        detector.recordTaskStart(worker, MDC_STORE.get());
        new RequestHandler().handleFixed("req-001", "user-42");
        detector.recordTaskEnd(worker, MDC_STORE.get());
    }
}
