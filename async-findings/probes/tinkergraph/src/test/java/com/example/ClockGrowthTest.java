package com.example;

import java.lang.management.ManagementFactory;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.TestMethodOrder;
import se.deversity.asynctest.AfterEachInvocation;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * The library's own memory, without TinkerGraph: every round makes 200 objects, which are kept, and each of the 8 bodies
 * writes a volatile field of each of them, after reading and writing one volatile field that all bodies share. 200 rounds, once with platform threads and once with the default virtual
 * threads. Run with the agent and fields=true.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ClockGrowthTest {
    static final int ROUNDS = 200;
    static final Queue<Box> kept = new ConcurrentLinkedQueue<>();
    static final Box[] round8 = new Box[200];
    static final Box hub = new Box();
    static int round;
    static long started;

    static final class Box {
        volatile int value;
    }

    @Order(1)
    @AsyncTest(threads = 8, invocations = ROUNDS, timeoutMs = 300_000, useVirtualThreads = false)
    void platformThreads() {
        body();
    }

    @Order(2)
    @AsyncTest(threads = 8, invocations = ROUNDS, timeoutMs = 300_000)
    void virtualThreads() {
        body();
    }

    void body() {
        // one long-lived volatile field that every body reads and writes, as a counter or a generation number is
        hub.value++;
        for (Box box : round8) {
            box.value = 1;
        }
    }

    @BeforeEachInvocation
    void freshBoxes() {
        for (int i = 0; i < round8.length; i++) {
            round8[i] = new Box();
            kept.add(round8[i]);
        }
    }

    @AfterEachInvocation
    void measure() {
        if (round == 0) started = System.nanoTime();
        if (++round % 50 == 0) {
            System.gc();
            System.out.println("RESULT clock growth: round " + round + ", objects kept " + kept.size() + ", heap in use "
                    + ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed() / (1 << 20) + " MB, "
                    + (System.nanoTime() - started) / 1_000_000 + " ms");
        }
        if (round == ROUNDS) {
            round = 0;
            kept.clear();
        }
    }
}
