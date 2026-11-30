package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import ch.qos.logback.classic.AsyncAppender;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

class LogbackAsyncAppenderProbeTest {
    private LoggerContext context;
    private ListAppender<ILoggingEvent> sink;
    private AsyncAppender async;
    private Logger logger;
    private final AtomicInteger appended = new AtomicInteger();

    @BeforeEach
    void setUp() {
        context = new LoggerContext();
        context.setMDCAdapter(new ch.qos.logback.classic.util.LogbackMDCAdapter());
        context.start();
        sink = new ListAppender<>();
        sink.setContext(context);
        sink.start();
        async = new AsyncAppender();
        async.setContext(context);
        async.setQueueSize(1_000_000);
        async.setDiscardingThreshold(0);
        async.addAppender(sink);
        async.start();
        logger = context.getLogger("probe");
    }

    @AfterEach
    void tearDown() {
        async.stop();
        context.getStatusManager().getCopyOfStatusList().forEach(s -> System.out.println("PROBE status: " + s));
        assertEquals(appended.get(), sink.list.size(), "an appended event was lost");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void concurrentAppendLosesNothing() {
        ILoggingEvent event = new LoggingEvent(Logger.class.getName(), logger, Level.INFO, "probe", null, null);
        async.doAppend(event);
        appended.incrementAndGet();
    }
}
