package com.example;

import io.micronaut.context.ApplicationContext;
import io.micronaut.inject.qualifiers.Qualifiers;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** Eight workers register a named singleton each round and look the type up while the others register. */
class RegisterTest {
    static ApplicationContext ctx; static final AtomicInteger seq = new AtomicInteger(), errs = new AtomicInteger(), ok = new AtomicInteger();
    static final java.util.concurrent.ConcurrentHashMap<String, Integer> kinds = new java.util.concurrent.ConcurrentHashMap<>();

    @BeforeAll static void start() { ctx = ApplicationContext.run(); }

    @AsyncTest(threads = 8, invocations = 30, detectAll = true, timeoutMs = 60_000, useVirtualThreads = false)
    void register() {
        int i = seq.getAndIncrement();
        try {
            ctx.registerSingleton(String.class, "s" + i, Qualifiers.byName("n" + i), false);
            ctx.getBeansOfType(String.class);
            ok.incrementAndGet();
        } catch (RuntimeException e) { errs.incrementAndGet(); kinds.merge(e.getClass().getName(), 1, Integer::sum); }
    }

    @AfterAll static void report() { System.out.println("RESULT RegisterTest ok=" + ok + " exceptions=" + errs + " " + kinds); ctx.close(); }
}
