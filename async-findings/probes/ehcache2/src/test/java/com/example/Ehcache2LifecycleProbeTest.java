package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import net.sf.ehcache.CacheManager;
import net.sf.ehcache.Ehcache;
import net.sf.ehcache.Element;
import net.sf.ehcache.config.CacheConfiguration;
import net.sf.ehcache.config.Configuration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants for Ehcache 2 while caches are added and removed concurrently with use: addCacheIfAbsent never
 * throws; get/put on a cache either works or fails with the documented "not alive" IllegalStateException;
 * nothing else is thrown; a value put and read back on a live cache is the value put.
 */
class Ehcache2LifecycleProbeTest {
    private CacheManager cm;
    private final AtomicInteger wrong = new AtomicInteger();
    private final AtomicInteger notAlive = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();
    private final Map<String, StackTraceElement[]> firstByType = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() {
        Configuration cfg = new Configuration().name("probe" + System.nanoTime());
        cfg.setUpdateCheck(false);
        cfg.defaultCache(new CacheConfiguration("default", 1000).eternal(true));
        cm = CacheManager.newInstance(cfg);
    }

    @AfterEach
    void tearDown() {
        cm.shutdown();
        System.out.println("PROBE-NOTALIVE " + notAlive.get());
        firstByType.forEach((k, st) -> System.out.println("PROBE-EXC " + k + "\n  at " + String.join("\n  at ", java.util.Arrays.stream(st).limit(10).map(String::valueOf).toList())));
        assertEquals(0, errors.get(), "unexpected exceptions");
        assertEquals(0, wrong.get(), "a live cache returned a different value than was put");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void useWhileAddingAndRemoving() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        String name = "c" + r.nextInt(4);
        try {
            int op = r.nextInt(20);
            if (op == 0) {
                cm.removeCache(name);
            } else if (op < 4) {
                cm.addCacheIfAbsent(name);
            } else {
                Ehcache c = cm.getEhcache(name);
                if (c == null) return;
                int k = r.nextInt(1 << 20);
                c.put(new Element(k, "v" + k));
                Element e = c.get(k);
                if (e != null && !("v" + k).equals(e.getObjectValue())) wrong.incrementAndGet();
            }
        } catch (IllegalStateException e) {
            if (String.valueOf(e.getMessage()).contains("not alive")) notAlive.incrementAndGet();
            else { errors.incrementAndGet(); firstByType.putIfAbsent(String.valueOf(e), e.getStackTrace()); }
        } catch (RuntimeException e) {
            errors.incrementAndGet();
            firstByType.putIfAbsent(String.valueOf(e), e.getStackTrace());
        }
    }
}
