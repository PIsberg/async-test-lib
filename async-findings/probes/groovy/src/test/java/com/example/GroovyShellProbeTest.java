package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import groovy.lang.Binding;
import groovy.lang.GroovyShell;
import groovy.lang.Script;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** One shared GroovyShell: scripts parsed and run from 6 threads, with metaclass lookups on shared Java and Groovy classes. */
class GroovyShellProbeTest {
    GroovyShell shell;
    Script shared;
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() {
        shell = new GroovyShell();
        shared = shell.parse("def sq(x) { x * x }; sq(n) + [1,2,3].collect { it * n }.sum() + 'ab'.size()");
    }

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " wrong=" + wrong + " errors=" + errors);
        assertEquals(0, errors.get(), "script threw");
        assertEquals(0, wrong.get(), "script returned a wrong value");
    }

    @AsyncTest(threads = 6, invocations = 50, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try {
            // fresh script object per body (a Script instance is not thread safe), same compiled class
            Script s = shell.parse("def sq(x) { x * x }; sq(n) + [1,2,3].collect { it * n }.sum() + 'ab'.size()");
            Binding b = new Binding();
            b.setVariable("n", n);
            s.setBinding(b);
            long want = (long) n * n + 6L * n + 2;
            if (((Number) s.run()).longValue() != want) wrong.incrementAndGet();
            // a map/closure/String-method mix that goes through the shared MetaClassRegistry
            Object r = new GroovyShell(new Binding(java.util.Map.of("n", n))).evaluate("[a: n, b: n + 1].collectEntries { k, v -> [(k.toUpperCase()): v] }.values().sum() + 'x'.padLeft(3).length()");
            if (((Number) r).longValue() != 2L * n + 1 + 3) wrong.incrementAndGet();
        } catch (Throwable e) {
            errors.incrementAndGet();
            System.out.println("PROBE error " + e);
        }
    }
}
