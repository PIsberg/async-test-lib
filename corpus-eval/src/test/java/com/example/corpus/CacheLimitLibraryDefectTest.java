package com.example.corpus;

// caught-by #1879: INVARIANT the cache holds no more than its limit after the run

import com.jayway.jsonpath.JsonPath;
import com.jayway.jsonpath.spi.cache.LRUCache;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The size rule for a bounded cache (#1719): once the workers are done, it must hold no more than
 * its limit. One assertion after a rendezvous checks that, so there is no ready-made spec for it.
 *
 * <p>The subject is JsonPath's {@code LRUCache} (async-findings report 15). It updates its map and
 * its queue in separate steps and ends up over its limit. The twin holds a lock around each whole
 * operation.
 */
class CacheLimitLibraryDefectTest {

    private static final int LIMIT = 8;
    private static final JsonPath[] PATHS = new JsonPath[4 * LIMIT];

    static {
        for (int i = 0; i < PATHS.length; i++) {
            PATHS[i] = JsonPath.compile("$.k" + i);
        }
    }

    private static void run(boolean locked) throws Throwable {
        LRUCache cache = new LRUCache(LIMIT);
        Lock lock = new ReentrantLock();
        // measured 2026-12-03 outside this runner: over the limit within 1 round on 16 cores, 10 on 2
        LibraryDefectRuns.run(LibraryDefectRuns.builder().threads(6).invocations(locked ? 50 : 500)
                .useVirtualThreads(false).timeoutMs(LibraryDefectRuns.timeoutMs()).licenseMockMode(true).build(), () -> {
            java.util.SplittableRandom random = LibraryDefectRuns.random(); // a replay draws what the failing round drew (#1943)
            for (int i = 0; i < 50; i++) {
                int k = random.nextInt(PATHS.length);
                if (locked) {
                    lock.lock();
                }
                try {
                    if (cache.get("$.k" + k) == null) {
                        cache.put("$.k" + k, PATHS[k]);
                    }
                } finally {
                    if (locked) {
                        lock.unlock();
                    }
                }
            }
            LibraryDefectRuns.meet(); // every worker is done
            assertTrue(cache.size() <= LIMIT, "limit " + LIMIT + ", holds " + cache.size());
        });
    }

    @Test
    @Tag("async-finding-1879")
    void jsonPathsCacheGoesOverItsLimit() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false));
        StringBuilder all = new StringBuilder();
        for (Throwable t = thrown; t != null; t = t.getCause()) {
            all.append(t).append('\n');
        }
        assertTrue(all.toString().contains("limit " + LIMIT + ", holds "), all.toString());
    }

    @Test
    void theSameCacheUnderALockStaysWithinIt() throws Throwable {
        run(true);
    }
}
