package com.example;

import java.util.concurrent.atomic.AtomicLong;
import org.apache.geode.cache.Cache;
import org.apache.geode.cache.Region;
import org.apache.geode.cache.RegionShortcut;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Eight workers claim keys with putIfAbsent then remove(key, "a"). A key can be claimed (removed) at most as
 * many times as it was created, so claims must never exceed creates. Region.remove(key, value) breaks that.
 */
class RemoveClaimTest {
    static final int KEYS = 200;
    static Cache cache; static Region<Integer, String> region;
    static final AtomicLong creates = new AtomicLong(), claims = new AtomicLong();

    @BeforeAll
    static void start() {
        cache = Probe.cache();
        region = cache.<Integer, String>createRegionFactory(RegionShortcut.LOCAL).create("claim");
    }

    @AsyncTest(threads = 8, invocations = 50, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void claim() {
        for (int k = 0; k < KEYS; k++) {
            if (region.putIfAbsent(k, "a") == null) creates.incrementAndGet();
            if (region.remove(k, "a")) claims.incrementAndGet();
        }
    }

    @AfterAll
    static void report() {
        System.out.println("RESULT creates=" + creates + " claims=" + claims + " extra=" + (claims.get() - creates.get()));
        cache.close();
        if (claims.get() > creates.get()) throw new AssertionError("claims " + claims + " > creates " + creates);
    }
}
