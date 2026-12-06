package com.example.regressions.arc;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Singleton;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * The beans the shutdown test looks up. Each counts its {@code @PostConstruct} and {@code @PreDestroy}
 * calls; {@link #duringInit} runs inside {@code @PostConstruct}, before the count, so a test can line
 * the container's shutdown up with a creation in flight.
 */
public final class Beans {

    static final AtomicInteger CREATED = new AtomicInteger();
    static final AtomicInteger DESTROYED = new AtomicInteger();
    static volatile Runnable duringInit = () -> { };

    private Beans() { /* holder */ }

    static void reset() {
        CREATED.set(0);
        DESTROYED.set(0);
    }

    /** Normal scoped: created on the first call through its client proxy. */
    @ApplicationScoped
    public static class App {
        @PostConstruct
        void init() {
            duringInit.run();
            CREATED.incrementAndGet();
        }

        @PreDestroy
        void done() {
            DESTROYED.incrementAndGet();
        }

        public int hello() {
            return 1;
        }
    }

    /** Pseudo-scope, no proxy: created by the lookup itself. */
    @Singleton
    public static class Sing {
        @PostConstruct
        void init() {
            duringInit.run();
            CREATED.incrementAndGet();
        }

        @PreDestroy
        void done() {
            DESTROYED.incrementAndGet();
        }

        public int hello() {
            return 1;
        }
    }
}
