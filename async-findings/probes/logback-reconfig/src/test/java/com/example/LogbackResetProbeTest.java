package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.util.LogbackMDCAdapter;
import ch.qos.logback.core.AppenderBase;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants while one thread at a time reconfigures a live Logback LoggerContext (reset + new appender, the
 * way Spring Boot and JMX reconfiguration do) and the others log and look up loggers: logging never throws;
 * getLogger(name) keeps returning one instance per name; afterwards exactly one appender is attached and one
 * event logged reaches it exactly once.
 */
class LogbackResetProbeTest {
    static final class CountingAppender extends AppenderBase<ILoggingEvent> {
        final AtomicInteger count = new AtomicInteger();
        @Override protected void append(ILoggingEvent e) { count.incrementAndGet(); }
    }

    private LoggerContext ctx;
    private final Object reconfigLock = new Object();
    private final Map<String, Logger> firstLogger = new ConcurrentHashMap<>();
    private final AtomicInteger mismatched = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();

    private CountingAppender install() {
        CountingAppender a = new CountingAppender();
        a.setContext(ctx);
        a.setName("count");
        a.start();
        Logger root = ctx.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        root.addAppender(a);
        return a;
    }

    @BeforeEach
    void setUp() {
        ctx = new LoggerContext();
        ctx.setMDCAdapter(new LogbackMDCAdapter());
        ctx.start();
        install();
    }

    @AfterEach
    void tearDown() {
        Logger root = ctx.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        int attached = 0;
        CountingAppender last = null;
        for (var it = root.iteratorForAppenders(); it.hasNext(); ) {
            var a = it.next();
            attached++;
            if (a instanceof CountingAppender c) last = c;
        }
        int before = last == null ? -1 : last.count.get();
        ctx.getLogger("after").info("after the run");
        int after = last == null ? -1 : last.count.get();
        ctx.stop();
        assertEquals(0, errors.get(), "log or getLogger calls that threw");
        assertEquals(0, mismatched.get(), "getLogger(name) returned a different instance for one name");
        assertEquals(1, attached, "appenders attached to root after the run");
        assertEquals(before + 1, after, "an event logged after the run reached the appender exactly once");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void logWhileReconfiguring() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        try {
            if (r.nextInt(30) == 0) {
                synchronized (reconfigLock) {
                    ctx.reset();
                    install();
                }
            } else {
                String name = "probe.l" + r.nextInt(32);
                Logger l = ctx.getLogger(name);
                Logger prev = firstLogger.putIfAbsent(name, l);
                if (prev != null && prev != l) mismatched.incrementAndGet();
                l.info("event {}", r.nextInt());
            }
        } catch (RuntimeException e) {
            errors.incrementAndGet();
            e.printStackTrace();
        }
    }
}
