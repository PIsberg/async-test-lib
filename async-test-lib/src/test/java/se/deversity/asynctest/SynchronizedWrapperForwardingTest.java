package se.deversity.asynctest;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.WorkerSlot;
import se.deversity.asynctest.report.Violation;

import java.util.AbstractMap;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A map that forwards to its own map, behind {@code Collections.synchronizedMap} (#1610).
 *
 * <p>XStream 1.4.21's {@code StringConverter} caches in {@code Collections.synchronizedMap(new
 * WeakCache())}, and {@code WeakCache} forwards {@code put} to a {@code WeakHashMap} of its own. Every
 * inner write runs under the wrapper's mutex, which {@code java.util} enters where nothing is woven,
 * so the inner map's writes looked unguarded: "WeakHashMap: write operations from 6 threads". The
 * bodies make the woven calls by hand: {@code AgentCollectionHooks.mapPut} on the wrapper, as the
 * user's call site is woven, and inside the forwarding map on the map it forwards to.
 */
class SynchronizedWrapperForwardingTest {

    /** Forwards to a {@code WeakHashMap} of its own, through the woven call a library's class makes. */
    static final class Forwarding extends AbstractMap<Object, Object> {
        private final Map<Object, Object> inner = new WeakHashMap<>();

        @Override
        public Object put(Object key, Object value) {
            return AgentCollectionHooks.mapPut(inner, key, value);
        }

        @Override
        public Set<Map.Entry<Object, Object>> entrySet() {
            return inner.entrySet();
        }
    }

    private static List<Violation> sharedCollectionFindings(boolean wrapped) throws Throwable {
        Map<Object, Object> cache = wrapped ? Collections.synchronizedMap(new Forwarding()) : new Forwarding();
        CyclicBarrier lineUp = new CyclicBarrier(2);
        try (AsyncFindings findings = AsyncFindings.collect()) {
            AsyncTestRunner.run(AsyncTestConfig.builder().threads(2).invocations(10)
                    .includes(new DetectorType[] {DetectorType.SHARED_COLLECTIONS}).timeoutMs(60_000)
                    .licenseMockMode(true).build(), () -> {
                int slot = WorkerSlot.current();
                lineUp.await(10, TimeUnit.SECONDS);
                for (int i = 0; i < 20; i++) {
                    AgentCollectionHooks.mapPut(cache, slot * 100 + i, "v");
                }
            });
            return findings.violationsFrom("SharedCollection");
        }
    }

    @Test
    void aForwardingMapBehindASynchronizedWrapperIsGuardedByItsMutex() throws Throwable {
        List<Violation> found = sharedCollectionFindings(true);
        assertTrue(found.isEmpty(), "every inner put ran under the synchronizedMap's mutex: " + found);
    }

    @Test
    void theSameForwardingMapWithNoWrapperIsReported() throws Throwable {
        List<Violation> found = sharedCollectionFindings(false);
        assertFalse(found.isEmpty(), "two workers put into the inner WeakHashMap with no lock at all");
    }
}
