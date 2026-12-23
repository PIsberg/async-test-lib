package com.example.corpus;

// caught-by #1876: SPEC SequentialSpec.winners

import org.apache.commons.jcs3.JCS;
import org.apache.commons.jcs3.access.CacheAccess;
import org.apache.commons.jcs3.access.exception.ObjectExistsException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.OperationHistory;
import se.deversity.asynctest.SequentialSpec;

import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import static com.example.corpus.LibraryDefectRuns.causeChain;
import static com.example.corpus.LibraryDefectRuns.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache Commons JCS 3.2.1: {@code CacheAccess.putSafe} promises to throw when the key already
 * holds a value, but checks and puts in two steps, so two callers can both win one key and the
 * second silently overwrites the first (async-findings report 10, #1876).
 *
 * <p>No detector names it: the check-then-act runs through the cache's own API (#1615). What
 * async-test-lib contributes is the contention, every worker of a round aiming at one key, and the
 * check: each call is recorded as a claim and checked against {@code SequentialSpec.winners(1)}, at
 * most one winner per key (#1940). The twin takes a lock around the call.
 */
class CommonsJcsLibraryDefectTest {

    private static void run(boolean locked) throws Throwable {
        Properties p = new Properties();
        p.setProperty("jcs.default", "");
        p.setProperty("jcs.default.cacheattributes", "org.apache.commons.jcs3.engine.CompositeCacheAttributes");
        p.setProperty("jcs.default.cacheattributes.MaxObjects", "100000");
        p.setProperty("jcs.default.cacheattributes.MemoryCacheName",
                "org.apache.commons.jcs3.engine.memory.lru.LRUMemoryCache");
        p.setProperty("jcs.default.elementattributes.IsEternal", "true");
        JCS.setConfigProperties(p);
        CacheAccess<Integer, String> cache = JCS.getInstance("corpus" + System.nanoTime());
        OperationHistory<CacheAccess<Integer, String>> history = OperationHistory.of(() -> cache);
        AtomicInteger bodies = new AtomicInteger();
        Lock lock = new ReentrantLock();
        try {
            LibraryDefectRuns.run(config(6, locked ? 50 : 300).build(), () -> {
                int key = bodies.getAndIncrement() / 6; // the workers of one round share a key
                history.call("claim", key, () -> {
                    if (locked) {
                        lock.lock();
                    }
                    try {
                        cache.putSafe(key, Thread.currentThread().getName());
                        return true;
                    } catch (ObjectExistsException lost) {
                        return false; // the documented outcome for every caller but one
                    } finally {
                        if (locked) {
                            lock.unlock();
                        }
                    }
                });
            });
            history.assertLinearizable(SequentialSpec.winners(1));
        } finally {
            JCS.shutdown();
        }
    }

    @Test
    @Tag("async-finding-1876")
    void putSafeLetsTwoCallersWinOneKey() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false));
        assertTrue(causeChain(thrown).contains("is not linearizable"), causeChain(thrown));
    }

    @Test
    void underALockOneCallerWins() throws Throwable {
        run(true);
    }
}
