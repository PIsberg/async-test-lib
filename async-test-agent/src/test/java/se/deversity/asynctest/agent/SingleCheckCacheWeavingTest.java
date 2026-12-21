package se.deversity.asynctest.agent;

import com.example.agentfixture.CachedHashBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.AtomicityValidator;
import se.deversity.asynctest.telemetry.TelemetryBridge;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The racy single-check cache of a primitive, {@code String.hashCode()}'s shape, on a fresh object in
 * one round: nothing can settle, so only what the writers stored tells it from a lost update (#1252).
 *
 * <p>Each case holds two threads between the check and the store, so both always miss.
 */
@Tag("e2e")
class SingleCheckCacheWeavingTest {

    @BeforeAll
    static void attach() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true");
    }

    @AfterEach
    void stopRegistry() {
        TelemetryRegistry.stop();
    }

    @Test
    @DisplayName("two threads caching the same computed hash are not a lost update")
    void theIdiomIsSilent() throws Exception {
        AtomicityValidator validator = judgeTwoThreads((bean, missed) ->
                assertEquals("probe".hashCode(), bean.cachedHash(missed)));

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();
        assertFalse(report.hasIssues(), report::toString);
        assertEquals(Map.of("sameComputedValue", 1), validator.verdictCounts("CachedHashBean.hash"),
                "silent because of this rule, not because the accesses never arrived");
    }

    @Test
    @DisplayName("a cached value that differs per caller is reported")
    void aValuePerCallerIsReported() throws Exception {
        assertReported("perCaller", (bean, missed) ->
                bean.cachedPerCaller(missed, Thread.currentThread().getName()));
    }

    @Test
    @DisplayName("an increment whose racing threads all store 1 is reported")
    void aLostIncrementIsReported() throws Exception {
        assertReported("count", CachedHashBean::countOne);
    }

    @Test
    @DisplayName("a start-once check that returns nothing it cached is reported")
    void aDoubleStartIsReported() throws Exception {
        assertReported("state", (bean, missed) -> bean.start(missed, "running"));
    }

    @Test
    @DisplayName("a start-once check that answers the state it saw is reported")
    void aDoubleStartThatAnswersIsReported() throws Exception {
        assertReported("startedAs", (bean, missed) -> bean.startAndAnswer(missed, "running"));
    }

    @Test
    @DisplayName("a cache another method reads without the check is reported")
    void anUncheckedReadIsReported() throws Exception {
        assertReported("peeked", (bean, missed) -> {
            bean.peek();
            bean.cachedPeeked(missed);
        });
    }

    @Test
    @DisplayName("a cache that reads the field again after the check is reported")
    void aSecondReadIsReported() throws Exception {
        assertReported("readTwice", CachedHashBean::cachedReadTwice);
    }

    private static void assertReported(String field, BiConsumer<CachedHashBean, Runnable> body)
            throws Exception {
        AtomicityValidator validator = judgeTwoThreads(body);
        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();
        assertTrue(report.unsafeFieldAccesses.stream()
                        .anyMatch(finding -> finding.contains("CachedHashBean." + field)),
                () -> "expected a finding on " + field + ", got " + report);
    }

    /** Runs {@code body} on two threads over one fresh bean, both held at the miss, in one round. */
    private static AtomicityValidator judgeTwoThreads(BiConsumer<CachedHashBean, Runnable> body)
            throws Exception {
        AtomicityValidator validator = new AtomicityValidator();
        Set<Long> workers = ConcurrentHashMap.newKeySet();
        CachedHashBean bean = new CachedHashBean();
        CyclicBarrier bothMissed = new CyclicBarrier(2);
        Map<String, Throwable> failures = new ConcurrentHashMap<>();
        try (TelemetryBridge ignored = TelemetryBridge.activateWithFilter(validator, workers::contains)) {
            validator.markInvocationStart();
            Thread[] threads = new Thread[2];
            for (int i = 0; i < threads.length; i++) {
                threads[i] = new Thread(() -> {
                    workers.add(Thread.currentThread().threadId());
                    body.accept(bean, () -> await(bothMissed));
                }, "cacher-" + i);
                threads[i].setUncaughtExceptionHandler((t, e) -> failures.put(t.getName(), e));
                threads[i].start();
            }
            for (Thread thread : threads) {
                thread.join(TimeUnit.SECONDS.toMillis(20));
                assertFalse(thread.isAlive(), thread.getName() + " did not finish");
            }
            TelemetryRegistry.flush();
        }
        assertNull(failures.get("cacher-0"));
        assertNull(failures.get("cacher-1"));
        return validator;
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (BrokenBarrierException | TimeoutException e) {
            throw new IllegalStateException("the two threads did not both miss", e);
        }
    }
}
