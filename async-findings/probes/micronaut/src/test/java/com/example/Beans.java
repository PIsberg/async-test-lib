package com.example;

import io.micronaut.cache.annotation.CacheInvalidate;
import io.micronaut.cache.annotation.Cacheable;
import io.micronaut.context.annotation.Prototype;
import io.micronaut.runtime.context.scope.Refreshable;
import io.micronaut.context.event.ApplicationEventListener;
import jakarta.inject.Singleton;
import java.util.concurrent.atomic.AtomicInteger;

public final class Beans {
    private Beans() {}
    public static final AtomicInteger LAZY = new AtomicInteger(), REF = new AtomicInteger(), PROTO = new AtomicInteger(),
        CACHED = new AtomicInteger(), EVENTS = new AtomicInteger(), PRE = new AtomicInteger(), DEST = new AtomicInteger();

    @Singleton
    public static class Lazy {
        public final int n = LAZY.incrementAndGet();
        public Lazy() { try { Thread.sleep(2); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
    }

    @Refreshable
    public static class Ref {
        public final int n = REF.incrementAndGet();
        public int id() { return n; }
    }

    public static final AtomicInteger DUP_NEW = new AtomicInteger(), DUP_POST = new AtomicInteger(), DUP_PRE = new AtomicInteger(), DUP_LIVE = new AtomicInteger(), DUP_MAXLIVE = new AtomicInteger();

    /** A refreshable bean standing for something costly: each construction opens a "resource" that PreDestroy closes. */
    @Refreshable
    public static class Pool {
        public Pool() {
            DUP_NEW.incrementAndGet(); int l = DUP_LIVE.incrementAndGet(); DUP_MAXLIVE.accumulateAndGet(l, Math::max);
            try { Thread.sleep(1); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        @jakarta.annotation.PostConstruct void open() { DUP_POST.incrementAndGet(); }
        @jakarta.annotation.PreDestroy void close() { DUP_PRE.incrementAndGet(); DUP_LIVE.decrementAndGet(); }
        public int ping() { return 1; }
    }

    @Prototype
    public static class Proto { public final int n = PROTO.incrementAndGet(); }

    @Singleton
    public static class Svc {
        @Cacheable("c")
        public String compute(int k) {
            CACHED.incrementAndGet();
            try { Thread.sleep(3); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return "v" + k;
        }
        @Cacheable(value = "c2", atomic = true)
        public String computeAtomic(int k) { CACHED.incrementAndGet(); try { Thread.sleep(3); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } return "v" + k; }
        @CacheInvalidate("c")
        public void inval(int k) { }
    }

    public record Evt(int i) {}

    @Singleton
    public static class Listener implements ApplicationEventListener<Evt> {
        @Override public void onApplicationEvent(Evt e) { EVENTS.incrementAndGet(); }
    }
}
