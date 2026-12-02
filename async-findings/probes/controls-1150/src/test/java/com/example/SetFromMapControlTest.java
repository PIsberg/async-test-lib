package com.example;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import se.deversity.asynctest.AsyncTest;

/**
 * E32 vs E33. Hibernate Validator's ValueExtractorResolver holds `Collections.newSetFromMap(new ConcurrentHashMap<>())`
 * (ValueExtractorResolver.java:51, 9.2.0.Final) and writes to it from every validating thread. E32 is that set,
 * thread-safe by construction, so a correct detector is silent. The plain-HashMap twin E33 is in
 * SetFromMapPlainControlTest, so a silent E32 means something only if E33 fires.
 */
class SetFromMapControlTest {
    private final Set<Integer> e32 = Collections.newSetFromMap(new ConcurrentHashMap<>());

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 120_000)
    void e32SetFromConcurrentMap() {
        e32.add(Thread.currentThread().hashCode() % 64);
        e32.contains(1);
    }
}
