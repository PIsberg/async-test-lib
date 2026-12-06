package com.example;

import java.nio.file.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.*;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.tinylog.Logger;
import se.deversity.asynctest.AsyncTest;

/** Eight workers log through one buffered rolling file writer (64 KB files); lines written counted against lines logged. */
class RollingTest {
    static Path dir;
    static final AtomicLong logged = new AtomicLong();

    @BeforeAll
    static void configure() throws Exception {
        dir = Files.createTempDirectory("tlr");
        System.setProperty("tinylog.writer", "rolling file");
        System.setProperty("tinylog.writer.file", dir.toString().replace('\\', '/') + "/log_{count}.txt");
        System.setProperty("tinylog.writer.format", "{message}");
        System.setProperty("tinylog.writer.backups", "100000");
        System.setProperty("tinylog.writer.policies", "size:4kb");
        System.setProperty("tinylog.writer.buffered", "true");
    }

    @AsyncTest(threads = 8, invocations = 3000, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void log() {
        Logger.info("M|{}|{}|xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx|E", Thread.currentThread().getId(), logged.incrementAndGet());
    }

    @AfterAll
    static void report() throws Exception {
        org.tinylog.provider.ProviderRegistry.getLoggingProvider().shutdown();
        long lines = 0; int files = 0;
        try (var s = Files.list(dir)) { for (var f : s.collect(Collectors.toList())) { files++; lines += Files.readAllLines(f).stream().filter(l -> l.startsWith("M|")).count(); } }
        System.out.println("RESULT logged=" + logged + " lines found=" + lines + " in " + files + " files");
    }
}
