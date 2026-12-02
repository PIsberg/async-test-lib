package com.example;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * E34. A HashMap filled once in @BeforeEach and only read by the 6 body threads, as jsoup's Safelist is (its constructor
 * fills HashMaps, the probe's setUp builds it, the bodies only look tags up). The writer finishes before any body
 * thread starts, so the read is ordered after the write and a correct detector is silent.
 */
class SetupPopulatedMapControlTest {
    private Map<String, Integer> table;

    @BeforeEach
    void setUp() {
        table = new HashMap<>();
        for (int i = 0; i < 20; i++) table.put("k" + i, i);
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 120_000)
    void e34ReadOnlyAfterSetup() {
        table.get("k" + (Thread.currentThread().hashCode() % 20 + 20) % 20);
        table.containsKey("k3");
    }
}
