package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.micronaut.context.ApplicationContext;
import io.micronaut.inject.qualifiers.Qualifiers;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AfterEachInvocation;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * Each round starts a fresh ApplicationContext; 16 threads each register 20 named String singletons at once. No call may
 * throw, and afterwards every registered bean must be found by its name. Fails on 5.3.0.
 */
class RegisterSingletonProbeTest {
    static final int THREADS = 16, PER_THREAD = 20;
    static final AtomicInteger ids = new AtomicInteger();
    static final LongAdder threw = new LongAdder(), missing = new LongAdder();
    static volatile ApplicationContext context;
    static volatile String firstThrow;

    @BeforeEachInvocation
    void freshContext() {
        context = ApplicationContext.run();
        ids.set(0);
    }

    @AsyncTest(threads = THREADS, invocations = 50, timeoutMs = 300_000, useVirtualThreads = false)
    void registerNamedSingletons() {
        for (int i = 0; i < PER_THREAD; i++) {
            int id = ids.getAndIncrement();
            try {
                context.registerSingleton(String.class, "bean" + id, Qualifiers.byName("n" + id));
            } catch (RuntimeException e) {
                threw.increment();
                if (firstThrow == null) firstThrow = String.valueOf(e);
            }
        }
    }

    @AfterEachInvocation
    void everyBeanIsThere() {
        for (int id = 0; id < THREADS * PER_THREAD; id++) {
            try {
                if (context.findBean(String.class, Qualifiers.byName("n" + id)).isEmpty()) missing.increment();
            } catch (RuntimeException e) {
                missing.increment();
                if (firstThrow == null) firstThrow = "lookup: " + e;
            }
        }
        context.close();
    }

    @AfterAll
    static void verify() {
        System.out.println("RESULT registerSingleton calls that threw=" + threw + " beans not found afterwards=" + missing + " first=" + firstThrow);
        assertEquals("0 threw, 0 missing", threw.sum() + " threw, " + missing.sum() + " missing");
    }
}
