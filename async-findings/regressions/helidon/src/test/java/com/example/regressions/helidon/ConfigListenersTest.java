package com.example.regressions.helidon;

// caught-by #2002: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.config.PollingStrategies;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.FileSystemException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;

import static com.example.regressions.helidon.Runs.causeChain;
import static com.example.regressions.helidon.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Helidon 27.0.2 {@code helidon-config}: {@code Config.onChange} adds the listener to
 * {@code ProviderImpl.listeners}, a plain {@code LinkedList}, with no lock, so listeners registered
 * from several threads at once are lost and never called on the next change (async-findings report
 * 138, defect 1, #2002). The report's {@code @AsyncTest} run (16 workers x 200 rounds) had 1 to 95
 * of 3,200 listeners called; a {@code CopyOnWriteArrayList} patch gave 3,200 of 3,200 in six runs.
 *
 * <p>8 workers x 50 rounds each register 20 listeners on one {@code Config} read from a polled file
 * under {@code target/}, 8,000 in all. After the run the file changes once, and every listener must
 * be called with the new value within 10 s. The twin registers the same 8,000 listeners with each
 * {@code onChange} call under one lock, and asserts all 8,000 were called.
 */
class ConfigListenersTest {

    private static final int THREADS = 8;
    private static final int ROUNDS = 50;
    private static final int PER_BODY = 20;
    private static final int TOTAL = THREADS * ROUNDS * PER_BODY;

    private static void run(boolean serialized) throws Throwable {
        Path dir = Files.createDirectories(Path.of("target", "helidon-config"));
        Path file = Files.createTempDirectory(dir, serialized ? "twin" : "buggy").resolve("app.properties");
        write(file, 0);
        Config cfg = Config.builder()
                .sources(ConfigSources.file(file).pollingStrategy(PollingStrategies.regular(Duration.ofMillis(5))).build())
                .disableEnvironmentVariablesSource().disableSystemPropertiesSource().build();
        AtomicInteger next = new AtomicInteger();
        AtomicIntegerArray called = new AtomicIntegerArray(TOTAL);
        AtomicInteger distinct = new AtomicInteger();
        Object lock = new Object();
        Usefulness.run(config(THREADS, ROUNDS).build(), () -> {
            for (int i = 0; i < PER_BODY; i++) {
                int id = next.getAndIncrement();
                Config pair = cfg.get("pair");
                if (serialized) {
                    synchronized (lock) {
                        pair.onChange(c -> mark(c, called, distinct, id));
                    }
                } else {
                    pair.onChange(c -> mark(c, called, distinct, id));
                }
            }
        });
        assertEquals(TOTAL, next.get(), "listeners registered");
        write(file, 1);
        for (int waited = 0; waited < 10_000 && distinct.get() < TOTAL; waited += 20) {
            Thread.sleep(20);
        }
        if (distinct.get() < TOTAL) {
            throw new AssertionError("Config.onChange listeners lost: " + distinct.get() + " of " + TOTAL
                    + " registered were called on the change");
        }
    }

    private static void mark(Config changed, AtomicIntegerArray called, AtomicInteger distinct, int id) {
        if (changed.get("a").asInt().orElse(-1) == 1 && called.compareAndSet(id, 0, 1)) {
            distinct.incrementAndGet();
        }
    }

    /** Replace the file in one move, so the poller never reads half of it. */
    private static void write(Path file, int n) throws Exception {
        Path tmp = file.resolveSibling("app.tmp");
        Files.writeString(tmp, "pair.a=" + n + "\npair.b=" + n + "\n");
        for (int attempt = 0; ; attempt++) {
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                return;
            } catch (FileSystemException heldOpenByThePoller) { // Windows
                if (attempt > 200) {
                    throw heldOpenByThePoller;
                }
                Thread.sleep(5);
            }
        }
    }

    @Test
    @Tag("async-finding-2002")
    void listenersRegisteredConcurrentlyAreLostAndNeverCalled() {
        Throwable thrown = assertThrows(AssertionError.class, () -> run(false));
        assertTrue(causeChain(thrown).contains("Config.onChange listeners lost"), causeChain(thrown));
    }

    @Test
    void listenersRegisteredUnderOneLockAreAllCalled() throws Throwable {
        run(true);
    }
}
