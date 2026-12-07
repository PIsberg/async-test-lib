package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.tinylog.Logger;
import se.deversity.asynctest.AsyncTest;

/**
 * Sixteen threads log through one buffered rolling file writer that rolls every 4 KB. Afterwards every line logged
 * must be in the files exactly once and intact. Fails on 2.8.1. Run it alone: tinylog is configured once per JVM.
 */
class LostLinesProbeTest {
    static final int THREADS = 16, ROUNDS = 80, PER_BODY = 10;
    static final String PAYLOAD = "x".repeat(60);
    static final AtomicInteger ids = new AtomicInteger();
    static Path dir;

    @BeforeAll
    static void configure() throws Exception {
        dir = Files.createTempDirectory("tinylog");
        System.setProperty("tinylog.writer", "rolling file");
        System.setProperty("tinylog.writer.file", dir.toString().replace('\\', '/') + "/log_{count}.txt");
        System.setProperty("tinylog.writer.format", "{message}");
        System.setProperty("tinylog.writer.policies", "size:4kb");
        System.setProperty("tinylog.writer.backups", "100000");
        System.setProperty("tinylog.writer.buffered", "true");
    }

    @AsyncTest(threads = THREADS, invocations = ROUNDS, timeoutMs = 600_000, useVirtualThreads = false)
    void logThroughOneRollingWriter() {
        for (int i = 0; i < PER_BODY; i++) Logger.info("M|" + ids.getAndIncrement() + "|" + PAYLOAD + "|E");
    }

    @AfterAll
    static void verify() throws Exception {
        org.tinylog.provider.ProviderRegistry.getLoggingProvider().shutdown();
        Map<Integer, Integer> seen = new HashMap<>();
        int torn = 0;
        try (var files = Files.list(dir)) {
            for (Path file : files.collect(Collectors.toList())) {
                for (String line : Files.readAllLines(file)) {
                    String[] parts = line.split("\\|");
                    if (parts.length != 4 || !parts[0].equals("M") || !parts[2].equals(PAYLOAD) || !parts[3].equals("E")) {
                        torn++;
                        continue;
                    }
                    seen.merge(Integer.parseInt(parts[1]), 1, Integer::sum);
                }
            }
        }
        int logged = ids.get(), missing = 0, duplicated = 0;
        for (int id = 0; id < logged; id++) {
            int count = seen.getOrDefault(id, 0);
            if (count == 0) missing++;
            else if (count > 1) duplicated++;
        }
        System.out.println("RESULT logged=" + logged + " missing=" + missing + " duplicated=" + duplicated + " torn lines=" + torn);
        assertEquals("0 missing, 0 duplicated, 0 torn", missing + " missing, " + duplicated + " duplicated, " + torn + " torn");
    }
}
