package com.example.regressions.micronaut;

import io.micronaut.runtime.context.scope.Refreshable;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * A {@code @Refreshable} bean standing for something costly to build, a connection pool or a client:
 * each construction is counted, {@code @PostConstruct} opens it and {@code @PreDestroy} closes it. The
 * constructor sleeps 1 ms, as the report's probe bean does, so construction takes as long as opening a
 * real resource would. The scoped proxy is a subclass, so it runs this constructor once too.
 */
@Refreshable
public class Pool {

    static final AtomicInteger BUILT = new AtomicInteger();
    static final AtomicInteger OPENED = new AtomicInteger();
    static final AtomicInteger CLOSED = new AtomicInteger();

    public Pool() {
        BUILT.incrementAndGet();
        try {
            Thread.sleep(1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @PostConstruct
    void open() {
        OPENED.incrementAndGet();
    }

    @PreDestroy
    void close() {
        CLOSED.incrementAndGet();
    }

    public int ping() {
        return 1;
    }

    static void reset() {
        BUILT.set(0);
        OPENED.set(0);
        CLOSED.set(0);
    }
}
