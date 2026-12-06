package com.example;

import static org.junit.jupiter.api.Assertions.*;

import io.rsocket.util.DefaultPayload;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import se.deversity.asynctest.AsyncTest;

/** Eight threads share one resumable client while the connection is cut on both sides every 50 ms. Passes on 1.1.5. */
class ResumeUnderCutsTest {
    static Echo echo;
    static ScheduledExecutorService cutter;
    static final AtomicInteger sent = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        echo = new Echo();
        cutter = Executors.newSingleThreadScheduledExecutor();
        cutter.scheduleWithFixedDelay(echo.proxy::cut, 50, 50, TimeUnit.MILLISECONDS);
    }

    @AsyncTest(threads = 8, invocations = 200, timeoutMs = 120_000)
    void requestsAreAnsweredAcrossCuts() throws Exception {
        String key = "k" + sent.incrementAndGet();
        echo.client.fireAndForget(DefaultPayload.create(key)).block(Duration.ofSeconds(20));
        assertEquals("re:" + key, echo.client.requestResponse(DefaultPayload.create(key)).map(Echo::text).block(Duration.ofSeconds(20)));
        Thread.sleep(5);
    }

    @AfterAll
    static void everythingArrivedOnce() throws Exception {
        cutter.shutdownNow();
        Thread.sleep(2000);
        long once = echo.fired.values().stream().filter(n -> n == 1).count();
        System.out.println("CUTS sent=" + sent + " fire-and-forget received exactly once=" + once);
        echo.close();
        assertEquals(sent.get(), once);
    }
}
