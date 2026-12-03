package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.Beans.App;
import com.example.Beans.One;
import com.example.Beans.Ping;
import com.example.Beans.Request;
import com.example.Beans.Resource;
import jakarta.enterprise.context.control.RequestContextController;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jboss.weld.environment.se.Weld;
import org.jboss.weld.environment.se.WeldContainer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Weld SE. Every body boots a fresh container and lets six threads reach its beans for the first
 * time at once: an application-scoped bean, a singleton and a produced singleton must each be built
 * once and be seen only fully built; each thread's request-scoped bean is its own; every
 * asynchronous event is observed once.
 */
class WeldProbeTest {
    static ExecutorService pool;
    static final AtomicInteger bodies = new AtomicInteger(), halfBuilt = new AtomicInteger(), twoInstances = new AtomicInteger(),
            foreignRequest = new AtomicInteger(), fired = new AtomicInteger();
    static final Map<String, Integer> failures = new ConcurrentHashMap<>();

    @BeforeAll
    static void start() {
        pool = Executors.newFixedThreadPool(48);
    }

    @AsyncTest(threads = 8, invocations = 25, detectAll = true, timeoutMs = 180000)
    void firstUseRaces() {
        int body = bodies.incrementAndGet();
        Weld weld = new Weld("probe-" + body).disableDiscovery()
                .beanClasses(App.class, One.class, Beans.Factory.class, Request.class, Beans.Listener.class);
        try (WeldContainer container = weld.initialize()) {
            CyclicBarrier together = new CyclicBarrier(6);
            List<Future<Object>> uses = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                String me = body + "-" + i;
                Callable<Object> use = () -> {
                    together.await(10, TimeUnit.SECONDS);
                    if (!"ready".equals(container.select(App.class).get().ready())) halfBuilt.incrementAndGet();
                    if (!"ready".equals(container.select(One.class).get().ready())) halfBuilt.incrementAndGet();
                    Resource resource = container.select(Resource.class).get();
                    RequestContextController context = container.select(RequestContextController.class).get();
                    context.activate();
                    try {
                        Request request = container.select(Request.class).get();
                        if (!me.equals(request.claim(me))) foreignRequest.incrementAndGet();
                    } finally {
                        context.deactivate();
                    }
                    fired.incrementAndGet();
                    container.getBeanManager().getEvent().select(Ping.class).fireAsync(new Ping(1)).toCompletableFuture().get(10, TimeUnit.SECONDS);
                    return resource;
                };
                uses.add(pool.submit(use));
            }
            Object first = uses.get(0).get(30, TimeUnit.SECONDS);
            for (Future<Object> f : uses) if (f.get(30, TimeUnit.SECONDS) != first) twoInstances.incrementAndGet();
        } catch (Exception e) {
            failures.merge(e.toString(), 1, Integer::sum);
        }
    }

    @AfterAll
    static void verify() {
        pool.shutdownNow();
        System.out.println("PROBE weld containers=" + bodies + " applicationBuilt=" + Beans.appBuilt + " singletonBuilt=" + Beans.singletonBuilt
                + " produced=" + Beans.produced + " seenHalfBuilt=" + halfBuilt + " differentProducedInstances=" + twoInstances
                + " requestBuilt=" + Beans.requestBuilt + " requestDestroyed=" + Beans.requestDestroyed + " foreignRequestBean=" + foreignRequest
                + " eventsFired=" + fired + " observed=" + Beans.observed + " failures=" + failures);
        assertEquals(bodies.get(), Beans.appBuilt.get(), "application scoped bean built more than once");
        assertEquals(bodies.get(), Beans.singletonBuilt.get(), "singleton built more than once");
        assertEquals(bodies.get(), Beans.produced.get(), "producer ran more than once");
        assertEquals(0, halfBuilt.get() + twoInstances.get() + foreignRequest.get(), "a bean was shared wrongly");
        assertEquals(fired.get(), Beans.observed.get(), "events lost or repeated");
    }
}
