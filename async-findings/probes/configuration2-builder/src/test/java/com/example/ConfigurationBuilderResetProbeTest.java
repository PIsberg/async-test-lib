package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.nio.file.Files;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.configuration2.PropertiesConfiguration;
import org.apache.commons.configuration2.builder.FileBasedConfigurationBuilder;
import org.apache.commons.configuration2.builder.fluent.Parameters;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariant: a FileBasedConfigurationBuilder (configuration builders are documented as thread-safe) whose result
 * is reset now and then by one thread always hands out a configuration with the file's content; getConfiguration
 * never throws or returns null.
 */
class ConfigurationBuilderResetProbeTest {
    private FileBasedConfigurationBuilder<PropertiesConfiguration> builder;
    private File file;
    private final AtomicInteger wrong = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();
    private final Map<String, StackTraceElement[]> firstByType = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        file = File.createTempFile("probe", ".properties");
        Files.writeString(file.toPath(), "probe.key=expected\nprobe.n=42\n");
        builder = new FileBasedConfigurationBuilder<>(PropertiesConfiguration.class)
                .configure(new Parameters().properties().setFile(file));
    }

    @AfterEach
    void tearDown() {
        file.delete();
        firstByType.forEach((k, st) -> System.out.println("PROBE-EXC " + k + "\n  at " + String.join("\n  at ", java.util.Arrays.stream(st).limit(10).map(String::valueOf).toList())));
        assertEquals(0, errors.get(), "getConfiguration/resetResult calls that threw");
        assertEquals(0, wrong.get(), "configurations without the file's content");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void getWhileResetting() {
        try {
            if (ThreadLocalRandom.current().nextInt(10) == 0) {
                builder.resetResult();
            } else {
                PropertiesConfiguration c = builder.getConfiguration();
                if (c == null || !"expected".equals(c.getString("probe.key")) || c.getInt("probe.n") != 42) {
                    wrong.incrementAndGet();
                }
            }
        } catch (Exception e) {
            errors.incrementAndGet();
            firstByType.putIfAbsent(String.valueOf(e), e.getStackTrace());
        }
    }
}
