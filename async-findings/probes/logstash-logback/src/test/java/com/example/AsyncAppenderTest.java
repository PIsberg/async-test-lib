package com.example;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.core.FileAppender;
import java.nio.file.*;
import java.util.concurrent.atomic.AtomicLong;
import net.logstash.logback.appender.LoggingEventAsyncDisruptorAppender;
import net.logstash.logback.encoder.LogstashEncoder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.slf4j.LoggerFactory;
import se.deversity.asynctest.AsyncTest;

/** Eight workers log through a logstash async disruptor appender (ring never full); events in the file counted after stop. */
class AsyncAppenderTest {
    static Path file;
    static LoggerContext ctx;
    static final AtomicLong logged = new AtomicLong();

    @BeforeAll
    static void setup() throws Exception {
        file = Files.createTempDirectory("lst").resolve("log.json");
        ctx = (LoggerContext) LoggerFactory.getILoggerFactory();
        ctx.reset();
        var enc = new LogstashEncoder(); enc.setContext(ctx); enc.start();
        var fa = new FileAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        fa.setContext(ctx); fa.setFile(file.toString()); fa.setEncoder(enc); fa.setName("file");
        var async = new LoggingEventAsyncDisruptorAppender();
        async.setContext(ctx); async.setName("async"); async.setRingBufferSize(1 << 21);
        async.addAppender(fa); async.start();
        ctx.getLogger("ROOT").addAppender(async);
    }

    @AsyncTest(threads = 8, invocations = 3000, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void log() {
        LoggerFactory.getLogger("probe").info("M|{}|E", logged.incrementAndGet());
    }

    @AfterAll
    static void report() throws Exception {
        ctx.stop();
        long lines = Files.readAllLines(file).stream().filter(l -> l.contains("M|")).count();
        System.out.println("RESULT logged=" + logged + " lines in file=" + lines);
    }
}
