package com.example;

import io.github.classgraph.ClassGraph;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;

/** Eight workers scan the same classpath at once. No assertion; the classes seen per scan are counted. */
class ScanTest {
    static final ConcurrentHashMap<Integer, LongAdder> seen = new ConcurrentHashMap<>();

    @AsyncTest(threads = 8, invocations = 25, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void scan() {
        try (var result = new ClassGraph().enableClasspath().acceptPackages("io.github.classgraph", "com.example").enableClassInfo().scan(2)) {
            seen.computeIfAbsent(result.getAllClasses().size(), k -> new LongAdder()).increment();
        }
    }

    @AfterAll
    static void report() {
        System.out.println("RESULT classes seen per scan -> scans " + new java.util.TreeMap<>(seen));
    }
}
