package se.deversity.asynctest.example;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.ConcurrentMapBlockingComputeDetector;
import se.deversity.asynctest.diagnostics.IssueSeverity;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test for RateCache.
 *
 * ========================================================================
 * DETECTOR: ConcurrentMapBlockingComputeDetector (DetectorType.CONCURRENT_MAP_BLOCKING_COMPUTE)
 * ========================================================================
 *
 * ConcurrentHashMap runs the function of computeIfAbsent with the key's bin locked.
 *
 * THE BUG:
 *   - RateCache.rateFetchedInTheMap: the function calls a remote service
 *
 * THE FIX:
 *   - RateCache.rate: the function stores a future, and the caller waits outside the map
 */
class RateCacheTest {

    private static final double RATE = 11.5;

    /** A thread per fetch, as a service client would have. */
    private static final Executor EXECUTOR = Thread::startVirtualThread;

    // -----------------------------------------------------------------------
    // Part 1: one caller at a time, both methods work.
    // -----------------------------------------------------------------------

    @Test
    void bothWorkSequentially() {
        var cache = new RateCache(EXECUTOR);

        assertEquals(RATE, cache.rateFetchedInTheMap("EUR", currency -> RATE));
        assertEquals(RATE, cache.rate("EUR", currency -> RATE));
    }

    // -----------------------------------------------------------------------
    // Part 2: the bug. "Aa" and "BB" have the same hash, so they share a bin.
    // -----------------------------------------------------------------------

    @Test
    void rateFetchedInTheMap_keepsAnotherKeyWaiting() throws InterruptedException {
        assertFalse(answersWhileAaIsFetched(RateCache::rateFetchedInTheMap), "BB waits for the fetch of Aa");
        assertTrue(answersWhileAaIsFetched(RateCache::rate), "and does not when the fetch runs outside the map");
    }

    private interface Method {
        double rate(RateCache cache, String currency, RateCache.Service service);
    }

    /** {@return whether BB is answered while the fetch of Aa is under way} */
    private static boolean answersWhileAaIsFetched(Method method) throws InterruptedException {
        var cache = new RateCache(EXECUTOR);
        var asked = new CountDownLatch(1);
        var answer = new CountDownLatch(1);
        var first = new Thread(() -> method.rate(cache, "Aa", currency -> {
            asked.countDown();
            await(answer);
            return RATE;
        }));
        first.start();
        asked.await();
        var second = new Thread(() -> method.rate(cache, "BB", currency -> RATE));
        second.start();
        boolean answered = second.join(Duration.ofMillis(500));
        answer.countDown();
        first.join();
        second.join();
        return answered;
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void rateFetchedInTheMap_isReported() throws InterruptedException {
        var detector = new ConcurrentMapBlockingComputeDetector();
        var cache = new RateCache(EXECUTOR);
        Runnable caller = () -> {
            detector.recordCompute(cache.fetchedInTheMap());
            cache.rateFetchedInTheMap("EUR", currency -> {
                detector.recordBlockingCall(cache.fetchedInTheMap(), "HttpClient.send");
                return RATE;
            });
        };
        var first = new Thread(caller);
        var second = new Thread(caller);
        first.start();
        second.start();
        first.join();
        second.join();

        var v = detector.analyze().structuredViolations.get(0);
        assertEquals("HttpClient.send", v.attributes().get("operation"));
        assertEquals("computeIfAbsent", v.attributes().get("method"));
        assertEquals(IssueSeverity.HIGH, v.severity());
    }

    // -----------------------------------------------------------------------
    // Part 3: under the runner. failOn = HIGH fails the test on a finding, so
    // switching rate() to rateFetchedInTheMap turns it red.
    // -----------------------------------------------------------------------

    private static final RateCache SHARED = new RateCache(EXECUTOR);

    private static double rate(String currency, RateCache.Service service) {
        return SHARED.rate(currency, service);
    }

    @AsyncTest(threads = 4, invocations = 5, includes = {DetectorType.CONCURRENT_MAP_BLOCKING_COMPUTE},
               failOn = FailOn.HIGH)
    void callersUnderTheRunner() {
        var detector = AsyncTestContext.concurrentMapBlockingComputeDetector();
        for (var map : new Object[] {SHARED.fetchedInTheMap(), SHARED.fetchedOutside()}) {
            detector.recordCompute(map);
        }
        assertEquals(RATE, rate("EUR", currency -> {
            detector.recordBlockingCall(SHARED.fetchedInTheMap(), "HttpClient.send");
            return RATE;
        }));
    }
}
