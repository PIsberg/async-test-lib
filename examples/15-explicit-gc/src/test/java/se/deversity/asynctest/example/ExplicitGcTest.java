package se.deversity.asynctest.example;

import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Demonstrates the ExplicitGcDetector (Phase 12).
 *
 * THE BUG: A cache manager calls System.gc() to hint memory reclamation
 * after eviction. In a concurrent stress test this triggers a full
 * stop-the-world pause, inflating operation latency unpredictably and
 * potentially causing artificial timeouts that mask the real behaviour.
 *
 * WHY @Test PASSES: Single-threaded execution and no latency assertions
 * mean the GC hint has no visible effect on the test result.
 *
 * WHY @AsyncTest DETECTS THE BUG: The detector records any
 * System.gc() call and reports it as a hygiene violation.
 */
class ExplicitGcTest {

    static class CacheManager {
        private final java.util.Map<String, Object> cache = new java.util.concurrent.ConcurrentHashMap<>();

        void evictAll() {
            cache.clear();
            System.gc(); // BUG: hints a full GC — never appropriate in concurrent code
        }

        void evictAllFixed() {
            cache.clear();
            // Fixed: just clear; let the JVM decide when to GC
        }

        void put(String key, Object value) { cache.put(key, value); }
        Object get(String key) { return cache.get(key); }
    }

    // =========================================================================
    // Part 1: @Test — passes, gives false confidence
    // =========================================================================

    @Test
    void part1_evictCache_singleThread() {
        CacheManager cache = new CacheManager();
        cache.put("user:1", "Alice");
        cache.evictAll(); // calls System.gc() but @Test doesn't care
        assertNull(cache.get("user:1"));
    }

    // =========================================================================
    // Part 2: @AsyncTest, where the detector reports the bug
    // =========================================================================

    /**
     * Every eviction asks for a full collection, from every worker.
     */
    @Disabled("Remove @Disabled to see the bug reported by ExplicitGcDetector")
    @AsyncTest(threads = 4, invocations = 3, failOn = FailOn.LOW,
            includes = DetectorType.EXPLICIT_GC)
    void part2_detectsExplicitGc() {
        CacheManager cache = new CacheManager();
        cache.put("user:1", "Alice");
        AsyncTestContext.explicitGcDetector()
                .recordGcInvocation(Thread.currentThread(), "CacheManager.evictAll");
        cache.evictAll();
    }

    // =========================================================================
    // Part 3: Fixed — no explicit GC
    // =========================================================================

    @Test
    void part3_fixed_noExplicitGc() {
        CacheManager cache = new CacheManager();
        cache.put("user:1", "Alice");
        cache.evictAllFixed(); // no System.gc()
        assertNull(cache.get("user:1"));
    }
}
