package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.jetty.util.thread.QueuedThreadPool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

class JettyQtpProbeTest {
    private QueuedThreadPool pool;
    private final AtomicInteger submitted = new AtomicInteger();
    private final AtomicInteger ran = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        pool = new QueuedThreadPool(8, 0);
        pool.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        long end = System.nanoTime() + 10_000_000_000L;
        while (ran.get() < submitted.get() && System.nanoTime() < end) {
            Thread.sleep(5);
        }
        pool.stop();
        Thread.sleep(1000);
        long alive = Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().startsWith("qtp") && t.isAlive()).count();
        System.out.println("PROBE qtp threads alive after stop: " + alive);
        assertEquals(0, alive, "Jetty pool threads still alive after stop()");
        assertEquals(submitted.get(), ran.get(), "a submitted task was lost or run twice");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void executeRunsEveryTaskOnce() {
        submitted.incrementAndGet();
        pool.execute(ran::incrementAndGet);
    }
}
