package com.example;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.inject.Singleton;
import java.util.concurrent.atomic.AtomicInteger;

/** Beans the probes exercise; counters expose double construction and missed destruction. */
public final class Beans {
    private Beans() {}
    public static final AtomicInteger appCreated = new AtomicInteger(), appDestroyed = new AtomicInteger();
    public static final AtomicInteger singCreated = new AtomicInteger(), singDestroyed = new AtomicInteger();
    public static final AtomicInteger depCreated = new AtomicInteger(), depDestroyed = new AtomicInteger();
    public static final AtomicInteger reqCreated = new AtomicInteger(), reqDestroyed = new AtomicInteger();
    public static final AtomicInteger observed = new AtomicInteger(), observedAsync = new AtomicInteger();

    public static final AtomicInteger lateCreated = new AtomicInteger(), lateDestroyed = new AtomicInteger();
    /** Nanoseconds a bean spends in its @PostConstruct, to widen the window of a concurrent shutdown. */
    public static volatile long initNanos = 0;
    /** System.nanoTime() at which the last App and Sing @PostConstruct began, 0 if none did. */
    public static volatile long appInitAt, singInitAt;

    static void slow() { if (initNanos > 0) java.util.concurrent.locks.LockSupport.parkNanos(initNanos); }

    public static void reset() {
        lateCreated.set(0); lateDestroyed.set(0);
        appInitAt = 0; singInitAt = 0;
        for (var a : new AtomicInteger[] {appCreated, appDestroyed, singCreated, singDestroyed, depCreated, depDestroyed,
                reqCreated, reqDestroyed, observed, observedAsync}) a.set(0);
    }

    @ApplicationScoped
    public static class App {
        volatile int ready;
        @PostConstruct void init() { appInitAt = System.nanoTime(); slow(); appCreated.incrementAndGet(); Thread.yield(); ready = 1; }
        @PreDestroy void done() { appDestroyed.incrementAndGet(); }
        public int hello() { return ready; }
    }

    @Singleton
    public static class Sing {
        volatile int ready;
        @PostConstruct void init() { singInitAt = System.nanoTime(); slow(); singCreated.incrementAndGet(); Thread.yield(); ready = 1; }
        @PreDestroy void done() { singDestroyed.incrementAndGet(); }
        public int hello() { return ready; }
    }

    @Dependent
    public static class Dep {
        @PostConstruct void init() { depCreated.incrementAndGet(); }
        @PreDestroy void done() { depDestroyed.incrementAndGet(); }
    }

    @RequestScoped
    public static class Req {
        final long owner = Thread.currentThread().threadId();
        volatile String value;
        @PostConstruct void init() { slow(); reqCreated.incrementAndGet(); }
        @PreDestroy void done() { reqDestroyed.incrementAndGet(); }
        public String value() { return value; }
        public void set(String v) { value = v; }
    }

    /** First used during shutdown, from Closer's @PreDestroy. */
    @ApplicationScoped
    public static class Late {
        @PostConstruct void init() { lateCreated.incrementAndGet(); }
        @PreDestroy void done() { lateDestroyed.incrementAndGet(); }
        public void ping() {}
    }

    @ApplicationScoped
    public static class Closer {
        @jakarta.inject.Inject Late late;
        public void ping() {}
        @PreDestroy void done() { late.ping(); }
    }

    @ApplicationScoped
    public static class Obs {
        void on(@Observes String s) { observed.incrementAndGet(); }
        void onAsync(@ObservesAsync Integer i) { observedAsync.incrementAndGet(); }
    }
}
