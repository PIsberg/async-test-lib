package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.AbstractConfiguration;
import org.apache.logging.log4j.core.config.ConfigurationSource;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariant: Log4j 2 waits for in-flight events before it stops a replaced configuration's appenders, so
 * while one thread in 30 swaps the configuration, every logged event still reaches an appender, exactly once.
 */
class Log4j2ReconfigureProbeTest {
    static final AtomicInteger DELIVERED = new AtomicInteger();
    static final AtomicInteger REJECTED = new AtomicInteger();

    static final class CountingAppender extends AbstractAppender {
        CountingAppender(String name) { super(name, null, null, true, Property.EMPTY_ARRAY); }
        @Override public void append(LogEvent event) {
            if (!isStarted()) { REJECTED.incrementAndGet(); return; }
            DELIVERED.incrementAndGet();
        }
    }

    static final class CountingConfiguration extends AbstractConfiguration {
        CountingConfiguration(LoggerContext ctx) { super(ctx, ConfigurationSource.NULL_SOURCE); }
        @Override protected void doConfigure() {
            CountingAppender a = new CountingAppender("count");
            a.start();
            addAppender(a);
            LoggerConfig root = getRootLogger();
            root.setLevel(Level.ALL);
            root.addAppender(a, Level.ALL, null);
        }
    }

    private LoggerContext ctx;
    private Logger logger;
    private final AtomicInteger logged = new AtomicInteger();

    @BeforeEach
    void setUp() {
        DELIVERED.set(0);
        REJECTED.set(0);
        ctx = new LoggerContext("probe" + System.nanoTime());
        ctx.start(new CountingConfiguration(ctx));
        logger = ctx.getLogger("probe");
    }

    @AfterEach
    void tearDown() {
        ctx.stop();
        assertEquals(0, REJECTED.get(), "events handed to a stopped appender");
        assertEquals(logged.get(), DELIVERED.get(), "events logged vs delivered");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void logWhileReconfiguring() {
        if (ThreadLocalRandom.current().nextInt(30) == 0) {
            ctx.setConfiguration(new CountingConfiguration(ctx));
        } else {
            logger.info("event");
            logged.incrementAndGet();
        }
    }
}
