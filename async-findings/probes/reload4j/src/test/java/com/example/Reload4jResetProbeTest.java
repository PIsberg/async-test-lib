package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.log4j.AppenderSkeleton;
import org.apache.log4j.Level;
import org.apache.log4j.LogManager;
import org.apache.log4j.Logger;
import org.apache.log4j.spi.LoggingEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants for reload4j (the maintained log4j 1.2) while one thread at a time resets and reconfigures the
 * repository and others log: logging and getLogger never throw; afterwards root has exactly one appender and an
 * event logged reaches it exactly once.
 */
class Reload4jResetProbeTest {
    static final class Counting extends AppenderSkeleton {
        final AtomicInteger count = new AtomicInteger();
        @Override protected void append(LoggingEvent e) { count.incrementAndGet(); }
        @Override public void close() { closed = true; }
        @Override public boolean requiresLayout() { return false; }
    }

    private final Object reconfig = new Object();
    private final AtomicInteger errors = new AtomicInteger();
    private final Map<String, StackTraceElement[]> firstByType = new ConcurrentHashMap<>();

    private void configure() {
        Logger root = Logger.getRootLogger();
        root.setLevel(Level.ALL);
        root.addAppender(new Counting());
    }

    @BeforeEach
    void setUp() {
        LogManager.resetConfiguration();
        configure();
    }

    @AfterEach
    void tearDown() {
        Logger root = Logger.getRootLogger();
        var appenders = Collections.list(root.getAllAppenders());
        Counting last = appenders.size() == 1 && appenders.get(0) instanceof Counting c ? c : null;
        int before = last == null ? -1 : last.count.get();
        Logger.getLogger("after").info("after the run");
        int after = last == null ? -1 : last.count.get();
        LogManager.resetConfiguration();
        firstByType.forEach((k, st) -> System.out.println("PROBE-EXC " + k + "\n  at " + String.join("\n  at ", java.util.Arrays.stream(st).limit(10).map(String::valueOf).toList())));
        assertEquals(0, errors.get(), "log/getLogger calls that threw");
        assertEquals(1, appenders.size(), "appenders on root after the run");
        assertEquals(before + 1, after, "an event logged after the run reached the appender exactly once");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void logWhileResetting() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        try {
            if (r.nextInt(30) == 0) {
                synchronized (reconfig) {
                    LogManager.resetConfiguration();
                    configure();
                }
            } else {
                Logger.getLogger("probe.l" + r.nextInt(32)).info("event " + r.nextInt());
            }
        } catch (RuntimeException e) {
            errors.incrementAndGet();
            firstByType.putIfAbsent(String.valueOf(e), e.getStackTrace());
        }
    }
}
