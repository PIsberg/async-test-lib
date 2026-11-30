package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariant: LogFactory.getLog(name) never throws or returns null, and the log works, while other threads call
 * LogFactory.release(contextClassLoader) / releaseAll() (what web containers do on redeploy).
 */
class LogFactoryReleaseProbeTest {
    private final AtomicInteger bad = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();
    private final Map<String, StackTraceElement[]> firstByType = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() {
        System.setProperty("org.apache.commons.logging.Log", "org.apache.commons.logging.impl.NoOpLog");
        LogFactory.releaseAll();
    }

    @AfterEach
    void tearDown() {
        firstByType.forEach((k, st) -> System.out.println("PROBE-EXC " + k + "\n  at " + String.join("\n  at ", java.util.Arrays.stream(st).limit(10).map(String::valueOf).toList())));
        assertEquals(0, errors.get(), "getLog/release calls that threw");
        assertEquals(0, bad.get(), "getLog returned null");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void getLogWhileReleasing() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        try {
            int op = r.nextInt(20);
            if (op == 0) {
                LogFactory.release(Thread.currentThread().getContextClassLoader());
            } else if (op == 1) {
                LogFactory.releaseAll();
            } else {
                Log log = LogFactory.getLog("probe.l" + r.nextInt(16));
                if (log == null) bad.incrementAndGet();
                else log.debug("event");
            }
        } catch (Throwable e) {
            errors.incrementAndGet();
            firstByType.putIfAbsent(String.valueOf(e), e.getStackTrace());
        }
    }
}
