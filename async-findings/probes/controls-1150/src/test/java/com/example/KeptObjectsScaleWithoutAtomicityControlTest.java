package com.example;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

/**
 * E44. Cost of a run whose bodies keep some objects alive, as a broker keeps its messages, and drop
 * others: each body writes and reads the fields of 100 objects it keeps and 100 it drops.
 */
class KeptObjectsScaleWithoutAtomicityControlTest {
    static final Queue<Node> kept = new ConcurrentLinkedQueue<>();
    static long begun;

    static final class Node {
        int value;
        int copy;
    }

    @BeforeAll
    static void start() {
        begun = System.nanoTime();
    }

    @AsyncTest(threads = 8, invocations = 400, timeoutMs = 600000, detectAll = true, excludes = DetectorType.ATOMICITY_VIOLATIONS)
    void churn() {
        for (int i = 0; i < 200; i++) {
            Node node = new Node();
            node.value = i;
            node.copy = node.value;
            if (i % 2 == 0) kept.add(node);
        }
    }

    @AfterAll
    static void report() {
        System.out.println("SCALE KeptObjectsScaleWithoutAtomicityControlTest rounds=400 ms=" + (System.nanoTime() - begun) / 1_000_000);
    }
}
