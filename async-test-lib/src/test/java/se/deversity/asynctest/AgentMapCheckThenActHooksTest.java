package se.deversity.asynctest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.NonAtomicConcurrentMapUpdateDetector;
import se.deversity.asynctest.diagnostics.TrustTier;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Check-then-act on a thread-safe map, reported through the woven map hooks alone.
 *
 * <p>{@code CONCURRENT_MAP_CHECK_THEN_ACT} is the detector for the most common misuse of the most
 * used concurrent class, {@code if (!map.containsKey(k)) map.put(k, v)} on a
 * {@code ConcurrentHashMap}, and until this feed it fired only when the code under test called
 * {@code recordCheckThenAct} about itself. Code that misuses the map does not do that. The agent
 * already substitutes every {@code Map.get}, {@code containsKey}, {@code put} and {@code remove}
 * call site, and the hooks dropped a {@code ConcurrentMap} receiver because each call alone is
 * atomic. The pair is what is not, so these cases go through the hooks exactly as woven code
 * would, record nothing by hand, and ask the detector for its report.
 *
 * <p>The racing cases line both threads up between the check and the act, which is the
 * interleaving that loses an update. Run one after the other, the second thread's check sees the
 * first thread's put, and that execution lost nothing.
 */
class AgentMapCheckThenActHooksTest {

    private static AsyncTestContext newContext() {
        return new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
    }

    /**
     * Runs {@code body} on two threads at once, each with {@code context} installed. The body gets
     * a {@code meet} action that returns once both threads have reached it.
     */
    private static void together(AsyncTestContext context, Consumer<Runnable> body)
            throws InterruptedException {
        CyclicBarrier barrier = new CyclicBarrier(2);
        Runnable meet = () -> {
            try {
                barrier.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            } catch (BrokenBarrierException | TimeoutException e) {
                throw new IllegalStateException(e);
            }
        };
        AtomicReference<Throwable> failure = new AtomicReference<>();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Thread t = new Thread(() -> {
                AsyncTestContext.install(context);
                try {
                    body.accept(meet);
                } catch (Throwable e) { // NOPMD AvoidCatchingThrowable - rethrown on the test thread
                    failure.set(e);
                } finally {
                    AsyncTestContext.uninstall();
                }
            }, "check-then-act-" + i);
            threads.add(t);
            t.start();
        }
        for (Thread t : threads) {
            t.join();
        }
        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }
    }

    private static NonAtomicConcurrentMapUpdateDetector.Report reportOf(AsyncTestContext context) {
        AsyncTestContext.install(context);
        try {
            return AsyncTestContext.nonAtomicConcurrentMapUpdateDetector().analyze();
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("containsKey then put on a ConcurrentHashMap from two threads is reported")
    void absentCheckThenPutIsReported() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> cache = new ConcurrentHashMap<>();

        together(context, meet -> {
            boolean present = AgentCollectionHooks.mapContainsKey(cache, "user-1");
            meet.run();
            if (!present) {
                AgentCollectionHooks.mapPut(cache, "user-1", new Object());
            }
        });

        NonAtomicConcurrentMapUpdateDetector.Report report = reportOf(context);
        assertTrue(report.hasIssues(),
                "both threads checked the key absent and then put their own value, which is the "
                        + "lost update putIfAbsent exists to prevent; the woven hooks are the only "
                        + "feed here, so silence means the pair was never recognised. " + report);
        assertTrue(report.violations.get(0).contains("user-1"), report.violations.toString());
        assertTrue(report.violations.get(0).contains("containsKey-then-put"),
                "the report names the shape it saw: " + report.violations);
    }

    @Test
    @DisplayName("get then put of a derived value on a ConcurrentHashMap from two threads is reported")
    void readModifyWriteIsReported() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> counts = new ConcurrentHashMap<>();
        // Above the Integer cache, so each thread's increment is its own instance; the cached
        // boxes are the documented false-negative boundary, pinned below.
        counts.put("hits", 1_000);

        together(context, meet -> {
            Integer seen = (Integer) AgentCollectionHooks.mapGet(counts, "hits");
            meet.run();
            AgentCollectionHooks.mapPut(counts, "hits", seen + 1);
        });

        assertTrue(reportOf(context).hasIssues(),
                "both threads read 1000 and wrote 1001, so one increment is gone; compute or "
                        + "merge makes the read-modify-write atomic");
        assertEquals(1_001, counts.get("hits"),
                "the lost update the finding describes really happened");
    }

    @Test
    @DisplayName("get then replace of a derived value on a ConcurrentHashMap from two threads is reported (#2095)")
    void readModifyReplaceIsReported() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> counts = new ConcurrentHashMap<>();
        counts.put("hits", 1_000);

        together(context, meet -> {
            Integer seen = (Integer) AgentCollectionHooks.mapGet(counts, "hits");
            meet.run();
            AgentCollectionHooks.mapReplace(counts, "hits", seen + 1);
        });

        assertTrue(reportOf(context).hasIssues(),
                "replace(k, v) overwrites whatever is there, like put: both threads read 1000 and "
                        + "wrote 1001: " + reportOf(context));
        assertEquals(1_001, counts.get("hits"), "the lost update really happened");
    }

    @Test
    @DisplayName("a get then replace(k, old, new) retry loop from two threads stays silent (#2095)")
    void compareAndReplaceLoopIsSilent() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> counts = new ConcurrentHashMap<>();
        counts.put("hits", 1_000);

        together(context, meet -> {
            Integer seen = (Integer) AgentCollectionHooks.mapGet(counts, "hits");
            meet.run();
            while (!AgentCollectionHooks.mapReplace(counts, "hits", seen, seen + 1)) {
                seen = (Integer) AgentCollectionHooks.mapGet(counts, "hits");
            }
        });

        assertEquals(1_002, counts.get("hits"), "no increment lost: the compare refused the stale one");
        assertFalse(reportOf(context).hasIssues(),
                "replace(k, old, new) compares and swaps in one step, the fix for get-then-put: "
                        + reportOf(context));
    }

    @Test
    @DisplayName("a swap that went through consumes its own key's check, so a later put of the key is no pair (#2095)")
    void aSwapConsumesItsOwnCheck() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> counts = new ConcurrentHashMap<>();
        counts.put("hits", 1_000);

        together(context, meet -> {
            Integer seen = (Integer) AgentCollectionHooks.mapGet(counts, "hits");
            meet.run();
            while (!AgentCollectionHooks.mapReplace(counts, "hits", seen, seen + 1)) {
                seen = (Integer) AgentCollectionHooks.mapGet(counts, "hits");
            }
            AgentCollectionHooks.mapPut(counts, "last", Thread.currentThread().getName());
            AgentCollectionHooks.mapPut(counts, "hits", 5_000 + seen); // after the swap, not after a check
        });

        assertFalse(reportOf(context).hasIssues(),
                "the get was the swap's own read, consumed by the swap: " + reportOf(context));
    }

    @Test
    @DisplayName("a swap on another map leaves this map's pending check, which a put then completes (#2095)")
    void aSwapOnAnotherMapLeavesTheCheck() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> counts = new ConcurrentHashMap<>();
        counts.put("hits", 1_000);
        Map<Object, Object> other = new ConcurrentHashMap<>();
        other.put("hits", 0);

        together(context, meet -> {
            Integer seen = (Integer) AgentCollectionHooks.mapGet(counts, "hits");
            meet.run();
            String mine = Thread.currentThread().getName(); // a key of its own, so every swap goes through
            other.put(mine, 0);
            assertTrue(AgentCollectionHooks.mapReplace(other, mine, 0, 1));
            AgentCollectionHooks.mapPut(counts, "hits", seen + 1);
        });

        assertTrue(reportOf(context).hasIssues(),
                "the swap was on another map, so the get-then-put on this one still lost an update: "
                        + reportOf(context));
    }

    @Test
    @DisplayName("getProperty then setProperty of one shared literal by every racer stays silent (#2095 twin)")
    void settingOneSharedPropertyValueIsExcused() throws InterruptedException {
        AsyncTestContext context = newContext();
        java.util.Properties props = new java.util.Properties();

        together(context, meet -> {
            String state = AgentCollectionHooks.propertiesGetProperty(props, "state");
            meet.run();
            if (state == null) {
                AgentCollectionHooks.propertiesSetProperty(props, "state", "started");
            }
        });

        assertFalse(reportOf(context).hasIssues(),
                "every caller set the same instance, which is what one setProperty would have left, "
                        + "as for a put: " + reportOf(context));
    }

    @Test
    @DisplayName("a replace that found no key stored nothing and is no act (#2095)")
    void aReplaceOfAnAbsentKeyIsNoAct() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> sessions = new ConcurrentHashMap<>();

        together(context, meet -> {
            Object seen = AgentCollectionHooks.mapGet(sessions, "s-1");
            meet.run();
            if (seen == null) {
                assertNull(AgentCollectionHooks.mapReplace(sessions, "s-1", new Object()));
            }
        });

        assertTrue(sessions.isEmpty());
        assertFalse(reportOf(context).hasIssues(),
                "replace on an absent key writes nothing, so nothing was lost: " + reportOf(context));
    }

    @Test
    @DisplayName("getProperty then setProperty on a shared Properties from two threads is reported (#2095)")
    void getPropertyThenSetPropertyIsReported() throws InterruptedException {
        AsyncTestContext context = newContext();
        java.util.Properties props = new java.util.Properties();

        together(context, meet -> {
            String owner = AgentCollectionHooks.propertiesGetProperty(props, "owner");
            meet.run();
            if (owner == null) {
                AgentCollectionHooks.propertiesSetProperty(props, "owner", Thread.currentThread().getName());
            }
        });

        assertTrue(reportOf(context).hasIssues(),
                "both threads found no owner and each set itself; the second overwrote the first: "
                        + reportOf(context));
    }

    @Test
    @DisplayName("get then put of one shared instance by every racer stays silent")
    void installingOneSharedInstanceAfterAGetIsExcused() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> current = new ConcurrentHashMap<>();
        current.put("generation", new Object());
        Object generation = new Object();

        together(context, meet -> {
            boolean stale = AgentCollectionHooks.mapGet(current, "generation") != generation;
            meet.run();
            if (stale) {
                AgentCollectionHooks.mapPut(current, "generation", generation);
            }
        });

        assertFalse(reportOf(context).hasIssues(),
                "every caller installed the same generation object, so whichever put lands last "
                        + "the map holds what putIfAbsent would have left; the hook cannot tell "
                        + "this from a derived value, and a false positive on the idiom is the "
                        + "worse of the two mistakes");
    }

    @Test
    @DisplayName("racers that all put one cached box are reported: an increment was lost (#996)")
    void cachedBoxIncrementIsReported() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> counts = new ConcurrentHashMap<>();
        counts.put("hits", 0);

        together(context, meet -> {
            Integer seen = (Integer) AgentCollectionHooks.mapGet(counts, "hits");
            meet.run();
            AgentCollectionHooks.mapPut(counts, "hits", seen + 1);
        });

        assertEquals(1, counts.get("hits"), "an increment was lost");
        assertTrue(reportOf(context).hasIssues(),
                "both racers put Integer.valueOf(1), which is one cached instance only because the "
                        + "JVM caches small boxes: the value was derived from the read, and an "
                        + "increment was lost: " + reportOf(context));
    }

    /** States a check-then-act moves a key through. */
    private enum Phase { IDLE, STARTED }

    @Test
    @DisplayName("racers that all put one enum constant after a check are reported (#996)")
    void enumConstantTransitionIsReported() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> phases = new ConcurrentHashMap<>();
        phases.put("job", Phase.IDLE);

        together(context, meet -> {
            boolean idle = AgentCollectionHooks.mapGet(phases, "job") == Phase.IDLE;
            meet.run();
            if (idle) {
                AgentCollectionHooks.mapPut(phases, "job", Phase.STARTED);
            }
        });

        assertTrue(reportOf(context).hasIssues(),
                "both racers saw IDLE and both moved the job to STARTED, so both believe they "
                        + "started it; the constant is shared by the enum, not chosen as a token: "
                        + reportOf(context));
    }

    @Test
    @DisplayName("get then remove on a ConcurrentHashMap from two threads is reported")
    void readThenRemoveIsReported() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> sessions = new ConcurrentHashMap<>();
        Object token = new Object();
        sessions.put("s", token);

        together(context, meet -> {
            boolean mine = AgentCollectionHooks.mapGet(sessions, "s") == token;
            meet.run();
            if (mine) {
                AgentCollectionHooks.mapRemove(sessions, "s");
            }
        });

        assertTrue(reportOf(context).hasIssues(),
                "remove(k) after a get that decided it is the check-then-act remove(k, v) exists for");
    }

    @Test
    @DisplayName("containsKey then put on a Collections.synchronizedMap from two threads is reported")
    void synchronizedWrapperCheckThenPutIsReported() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> registry = Collections.synchronizedMap(new HashMap<>());

        together(context, meet -> {
            boolean present = AgentCollectionHooks.mapContainsKey(registry, "k");
            meet.run();
            if (!present) {
                AgentCollectionHooks.mapPut(registry, "k", new Object());
            }
        });

        assertTrue(reportOf(context).hasIssues(),
                "each call on the wrapper takes its monitor and releases it, so the pair is as "
                        + "non-atomic as it is on a ConcurrentHashMap");
    }

    @Test
    @DisplayName("the same read-modify-write under the map's own monitor stays silent")
    void pairUnderTheMapsMonitorIsSilent() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> counts = Collections.synchronizedMap(new HashMap<>());
        counts.put("hits", 0);

        together(context, meet -> {
            meet.run();
            synchronized (counts) {
                Integer seen = (Integer) AgentCollectionHooks.mapGet(counts, "hits");
                AgentCollectionHooks.mapPut(counts, "hits", seen + 1);
            }
        });

        NonAtomicConcurrentMapUpdateDetector.Report report = reportOf(context);
        assertFalse(report.hasIssues(),
                "holding the wrapper's monitor across both calls is the documented way to make "
                        + "the pair atomic; reporting it would be a false positive. " + report);
        assertEquals(2, counts.get("hits"), "and indeed nothing was lost");
    }

    @Test
    @DisplayName("racing absent checks that all put one shared instance stay silent")
    void racersPuttingOneInstanceAreExcused() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> cache = new ConcurrentHashMap<>();
        Object canonical = new Object();

        together(context, meet -> {
            boolean present = AgentCollectionHooks.mapContainsKey(cache, "k");
            meet.run();
            if (!present) {
                AgentCollectionHooks.mapPut(cache, "k", canonical);
            }
        });

        assertFalse(reportOf(context).hasIssues(),
                "both callers put the same instance, so the map ends as putIfAbsent would leave "
                        + "it and no caller holds a value the map dropped");
    }

    @Test
    @DisplayName("a pair made by one thread only stays silent")
    void oneThreadIsSilent() {
        AsyncTestContext context = newContext();
        Map<Object, Object> cache = new ConcurrentHashMap<>();
        AsyncTestContext.install(context);
        try {
            for (int i = 0; i < 3; i++) {
                if (!AgentCollectionHooks.mapContainsKey(cache, "k" + i)) {
                    AgentCollectionHooks.mapPut(cache, "k" + i, new Object());
                }
            }
        } finally {
            AsyncTestContext.uninstall();
        }
        assertFalse(reportOf(context).hasIssues(), "nothing raced, so nothing was lost");
    }

    @Test
    @DisplayName("a check on one key and a put on another is not a pair")
    void differentKeysAreNotAPair() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> cache = new ConcurrentHashMap<>();

        together(context, meet -> {
            AgentCollectionHooks.mapContainsKey(cache, "checked");
            meet.run();
            AgentCollectionHooks.mapPut(cache, Thread.currentThread().getName(), new Object());
        });

        assertFalse(reportOf(context).hasIssues(),
                "the put names a key the check never read, so it acted on nothing it checked");
    }

    @Test
    @DisplayName("a present-key check followed by a put is not reported")
    void presentCheckThenPutIsNotAPair() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> flags = new ConcurrentHashMap<>();
        flags.put("k", Boolean.TRUE);

        together(context, meet -> {
            boolean present = AgentCollectionHooks.mapContainsKey(flags, "k");
            meet.run();
            if (present) {
                AgentCollectionHooks.mapPut(flags, "k", new Object());
            }
        });

        assertFalse(reportOf(context).hasIssues(),
                "containsKey answering true decides an overwrite, which loses nothing unless "
                        + "someone removes the key in between; the feed reports only the shapes "
                        + "that lose an update on their own");
    }

    @Test
    @DisplayName("a plain HashMap is left to the shared-collection detector")
    void plainMapIsNotThisDetectorsConcern() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> plain = new HashMap<>();

        together(context, meet -> {
            boolean present = AgentCollectionHooks.mapContainsKey(plain, "k");
            meet.run();
            if (!present) {
                synchronized (plain) { // keeps the HashMap itself intact; the pair is still racy
                    AgentCollectionHooks.mapPut(plain, "k", new Object());
                }
            }
        });

        assertFalse(reportOf(context).hasIssues(),
                "an unsynchronized HashMap is a data race on every call, which SHARED_COLLECTIONS "
                        + "reports; calling it a check-then-act too would report one bug twice");
    }

    @Test
    @DisplayName("the hooks still return what the map returned")
    void hooksReturnTheMapsAnswers() {
        AsyncTestContext context = newContext();
        Map<Object, Object> cache = new ConcurrentHashMap<>();
        AsyncTestContext.install(context);
        try {
            assertFalse(AgentCollectionHooks.mapContainsKey(cache, "k"));
            assertNull(AgentCollectionHooks.mapPut(cache, "k", "v"));
            assertTrue(AgentCollectionHooks.mapContainsKey(cache, "k"));
            assertEquals("v", AgentCollectionHooks.mapGet(cache, "k"));
            assertEquals("v", AgentCollectionHooks.mapRemove(cache, "k"));
            assertNull(AgentCollectionHooks.mapGet(cache, "k"));
            assertEquals(0, AgentCollectionHooks.mapSize(cache));
            assertTrue(AgentCollectionHooks.mapIsEmpty(cache));
            AgentCollectionHooks.mapPut(cache, "k", "v");
            assertEquals(1, AgentCollectionHooks.mapSize(cache));
            assertFalse(AgentCollectionHooks.mapIsEmpty(cache));
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a keyed pair's finding is graded VERDICT")
    void keyedPairIsAVerdict() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> cache = new ConcurrentHashMap<>();

        together(context, meet -> {
            boolean present = AgentCollectionHooks.mapContainsKey(cache, "user-1");
            meet.run();
            if (!present) {
                AgentCollectionHooks.mapPut(cache, "user-1", new Object());
            }
        });

        NonAtomicConcurrentMapUpdateDetector.Report report = reportOf(context);
        assertEquals(List.of(TrustTier.VERDICT),
                report.grades().stream().map(g -> g.tier()).toList(),
                "two threads put their own value for one key they both saw absent: the lost "
                        + "update itself, so the keyed finding keeps the detector's VERDICT. " + report);
    }

    // --- size or isEmpty, then put (#1249) ---------------------------------------------------

    @Test
    @DisplayName("size then put on a ConcurrentHashMap, with another thread's put between, is reported")
    void sizeCheckThenPutIsReported() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> admitted = new ConcurrentHashMap<>();

        together(context, meet -> {
            int size = AgentCollectionHooks.mapSize(admitted);
            meet.run();
            if (size < 1) { // a limit of one: both threads pass the check and both put
                AgentCollectionHooks.mapPut(admitted, Thread.currentThread().getName(), "in");
            }
        });

        NonAtomicConcurrentMapUpdateDetector.Report report = reportOf(context);
        assertEquals(2, admitted.size(), "the overfill the finding describes really happened");
        assertTrue(report.hasIssues(),
                "both threads saw the map below its limit and both put, so it holds two entries "
                        + "under a limit of one; no key is shared, so only the size check names the "
                        + "pair. " + report);
        assertTrue(report.violations.get(0).contains("size-then-put"),
                "the report names the shape it saw: " + report.violations);
        assertEquals(List.of(TrustTier.PROMPT),
                report.grades().stream().map(g -> g.tier()).toList(),
                "the agent cannot see that the put depended on the size, so a prompt: " + report);
    }

    @Test
    @DisplayName("isEmpty then put on a ConcurrentHashMap, with another thread's put between, is reported")
    void isEmptyCheckThenPutIsReported() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> defaults = new ConcurrentHashMap<>();

        together(context, meet -> {
            boolean empty = AgentCollectionHooks.mapIsEmpty(defaults);
            meet.run();
            if (empty) {
                AgentCollectionHooks.mapPut(defaults, Thread.currentThread().getName(), "seeded");
            }
        });

        NonAtomicConcurrentMapUpdateDetector.Report report = reportOf(context);
        assertTrue(report.hasIssues(),
                "both threads saw the map empty and both seeded it: " + report);
        assertTrue(report.violations.get(0).contains("isEmpty-then-put"), report.violations.toString());
    }

    @Test
    @DisplayName("size then remove, with another thread's remove between, is reported")
    void sizeCheckThenRemoveIsReported() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> recent = new ConcurrentHashMap<>();
        for (int i = 0; i < 3; i++) {
            recent.put("entry-" + i, "v");
        }

        together(context, meet -> {
            int size = AgentCollectionHooks.mapSize(recent);
            meet.run();
            if (size > 2) { // evict down to two: both threads see three, both evict
                AgentCollectionHooks.mapRemove(recent, "entry-" + Thread.currentThread().getName().charAt(15));
            }
        });

        NonAtomicConcurrentMapUpdateDetector.Report report = reportOf(context);
        assertEquals(1, recent.size(), "the over-eviction the finding describes really happened");
        assertTrue(report.hasIssues(), "both threads saw three entries and both evicted: " + report);
        assertTrue(report.violations.get(0).contains("size-then-remove"), report.violations.toString());
    }

    @Test
    @DisplayName("size then put with no other thread's put between stays silent")
    void sizeCheckThenPutWithNoWriteBetweenIsSilent() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> admitted = new ConcurrentHashMap<>();

        // One after the other: the second thread's check sees the first thread's put.
        for (int i = 0; i < 2; i++) {
            Thread t = new Thread(() -> {
                AsyncTestContext.install(context);
                try {
                    if (AgentCollectionHooks.mapSize(admitted) < 5) {
                        AgentCollectionHooks.mapPut(admitted, Thread.currentThread().getName(), "in");
                    }
                } finally {
                    AsyncTestContext.uninstall();
                }
            });
            t.start();
            t.join();
        }

        assertFalse(reportOf(context).hasIssues(),
                "each check still held when its put ran, so nothing was overfilled");
    }

    @Test
    @DisplayName("a put with no size check before it stays silent")
    void putsWithoutACheckAreSilent() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> seen = new ConcurrentHashMap<>();
        AgentCollectionHooks.mapSize(seen); // a check on another thread, never followed by a put

        together(context, meet -> {
            meet.run();
            AgentCollectionHooks.mapPut(seen, Thread.currentThread().getName(), "x");
        });

        assertFalse(reportOf(context).hasIssues(),
                "each put is atomic on its own; with no check before it there is no pair");
    }

    @Test
    @DisplayName("size then put with the map's monitor held across both stays silent")
    void sizeCheckThenPutUnderTheMonitorIsSilent() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> admitted = new ConcurrentHashMap<>();
        CountDownLatch checked = new CountDownLatch(1);
        CountDownLatch overtaken = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();

        Thread guarded = new Thread(() -> {
            AsyncTestContext.install(context);
            try {
                synchronized (admitted) {
                    int size = AgentCollectionHooks.mapSize(admitted);
                    checked.countDown();
                    // A ConcurrentHashMap's put takes no monitor, so the other thread's put lands
                    // here, between the check and the put: only the lock held across both excuses it.
                    overtaken.await(10, TimeUnit.SECONDS);
                    if (size < 5) {
                        AgentCollectionHooks.mapPut(admitted, "guarded", "in");
                    }
                }
            } catch (Throwable e) { // NOPMD AvoidCatchingThrowable - rethrown on the test thread
                failure.set(e);
            } finally {
                AsyncTestContext.uninstall();
            }
        });
        Thread other = new Thread(() -> {
            AsyncTestContext.install(context);
            try {
                checked.await(10, TimeUnit.SECONDS);
                AgentCollectionHooks.mapPut(admitted, "other", "in");
                overtaken.countDown();
            } catch (Throwable e) { // NOPMD AvoidCatchingThrowable - rethrown on the test thread
                failure.set(e);
            } finally {
                AsyncTestContext.uninstall();
            }
        });
        guarded.start();
        other.start();
        guarded.join();
        other.join();
        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }

        assertFalse(reportOf(context).hasIssues(),
                "the map's monitor was held from the check through the put, the excuse the keyed "
                        + "pairs get; another thread's put landed between, so only the lock can "
                        + "silence it: " + reportOf(context));
    }

    @Test
    @DisplayName("size then put on a plain HashMap is left to the shared-collection detector")
    void sizeCheckOnAPlainMapIsNotThisDetectorsConcern() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> plain = new HashMap<>();

        together(context, meet -> {
            int size;
            synchronized (plain) {
                size = AgentCollectionHooks.mapSize(plain);
            }
            meet.run();
            if (size < 1) {
                synchronized (plain) {
                    AgentCollectionHooks.mapPut(plain, Thread.currentThread().getName(), "in");
                }
            }
        });

        assertFalse(reportOf(context).hasIssues(),
                "a plain map races on every call, which SHARED_COLLECTIONS reports");
    }

    @Test
    @DisplayName("a get that missed, a value built, a putIfAbsent another thread won: reported through the hooks (#2008)")
    void aBuildThatLostItsPutIfAbsentIsReported() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> beans = new ConcurrentHashMap<>();

        together(context, meet -> {
            Object bean = AgentCollectionHooks.mapGet(beans, "scope");
            if (bean == null) {
                Object mine = new Object();
                meet.run();
                AgentCollectionHooks.mapPutIfAbsent(beans, "scope", mine);
            }
        });

        NonAtomicConcurrentMapUpdateDetector.Report report = reportOf(context);
        assertEquals(1, report.violations.size(), report.toString());
        assertTrue(report.violations.get(0).contains("get-then-putIfAbsent")
                && report.violations.get(0).contains("'scope'"), report.violations.toString());
    }

    @Test
    @DisplayName("racers offering one shared instance, the key itself or a box build nothing of their own (#2008)")
    void aPutIfAbsentOfNothingBuiltIsNotReported() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> classes = new ConcurrentHashMap<>();
        Map<Object, Object> interned = new ConcurrentHashMap<>();
        Map<Object, Object> claimed = new ConcurrentHashMap<>();
        Object loaded = new Object();
        String name = "com.example.Shared";

        together(context, meet -> {
            if (AgentCollectionHooks.mapGet(classes, "c") == null) { // a class loaded once, cached
                meet.run();
                AgentCollectionHooks.mapPutIfAbsent(classes, "c", loaded);
            }
            if (AgentCollectionHooks.mapGet(interned, name) == null) { // an interner
                meet.run();
                AgentCollectionHooks.mapPutIfAbsent(interned, name, name);
            }
            if (!AgentCollectionHooks.mapContainsKey(claimed, "job")) { // a claim
                meet.run();
                AgentCollectionHooks.mapPutIfAbsent(claimed, "job", Boolean.TRUE);
            }
        });

        NonAtomicConcurrentMapUpdateDetector.Report report = reportOf(context);
        assertFalse(report.hasIssues(), "no caller built a value of its own that the map dropped: " + report);
    }

    @Test
    @DisplayName("one thread's miss, its own stored putIfAbsent, then a refused one, is no race (#2008)")
    void aThreadRefusedByItsOwnEntryIsNotReported() {
        AsyncTestContext context = newContext();
        Map<Object, Object> registry = new ConcurrentHashMap<>();
        AsyncTestContext.install(context);
        try {
            assertNull(AgentCollectionHooks.mapGet(registry, "listener"));
            assertNull(AgentCollectionHooks.mapPutIfAbsent(registry, "listener", new Object()));
            AgentCollectionHooks.mapPutIfAbsent(registry, "listener", new Object()); // an idempotent register
        } finally {
            AsyncTestContext.uninstall();
        }
        NonAtomicConcurrentMapUpdateDetector.Report report = reportOf(context);
        assertFalse(report.hasIssues(), "one thread and no other: nothing raced. " + report);
    }

    // ---- #2115: isEmpty() then remove(key, sameQueue), through the queue and map hooks ----

    /** One named thread kept across steps, with {@code context} installed for each. */
    private static final class Role implements AutoCloseable {
        private final java.util.concurrent.ExecutorService thread;
        private final AsyncTestContext context;

        Role(String name, AsyncTestContext context) {
            this.thread = java.util.concurrent.Executors.newSingleThreadExecutor(r -> new Thread(r, name));
            this.context = context;
        }

        void run(Runnable step) throws Exception {
            thread.submit(() -> {
                AsyncTestContext.install(context);
                try {
                    step.run();
                } finally {
                    AsyncTestContext.uninstall();
                }
            }).get(10, TimeUnit.SECONDS);
        }

        @Override
        public void close() {
            thread.shutdownNow();
        }
    }

    /** A producer's woven offer to the queue mapped under "k", read back while still mapped. */
    @SuppressWarnings("unchecked")
    private static void offerAndReadBack(Map<Object, Object> jobs, String job) {
        java.util.Queue<Object> queue = (java.util.Queue<Object>) AgentCollectionHooks.mapGet(jobs, "k");
        assertTrue(AgentCollectionHooks.queueOffer(queue, job));
        assertTrue(queue == AgentCollectionHooks.mapGet(jobs, "k"), "still mapped");
    }

    @Test
    @DisplayName("an offer between a woven isEmpty() and remove(key, sameQueue) is reported through the hooks (#2115)")
    @SuppressWarnings("unchecked")
    void anOfferBetweenIsEmptyAndRemoveIsReportedThroughTheHooks() throws Exception {
        AsyncTestContext context = newContext();
        Map<Object, Object> jobs = new ConcurrentHashMap<>();
        java.util.Queue<Object> queue = new java.util.concurrent.ConcurrentLinkedQueue<>();
        jobs.put("k", queue);
        try (Role drainer = new Role("drainer", context); Role producer = new Role("producer", context)) {
            drainer.run(() -> assertTrue(AgentCollectionHooks.queueIsEmpty(
                    (java.util.Queue<Object>) AgentCollectionHooks.mapGet(jobs, "k"))));
            producer.run(() -> offerAndReadBack(jobs, "job-1"));
            drainer.run(() -> assertTrue(AgentCollectionHooks.mapRemove(jobs, "k", queue)));
        }
        String report = reportOf(context).toString();
        assertTrue(report.contains("key 'k': 1 member(s) lost (") && report.contains("found the collection empty "
                + "with isEmpty()"), "the hooked isEmpty must reach the detector, numbered before it asks: " + report);
    }

    @Test
    @DisplayName("a woven poll that returned a job after the isEmpty() withdraws the check (#2115)")
    @SuppressWarnings("unchecked")
    void aPollThatFoundAJobWithdrawsTheCheck() throws Exception {
        AsyncTestContext context = newContext();
        Map<Object, Object> jobs = new ConcurrentHashMap<>();
        java.util.Queue<Object> queue = new java.util.concurrent.ConcurrentLinkedQueue<>();
        jobs.put("k", queue);
        try (Role drainer = new Role("drainer", context); Role producer = new Role("producer", context)) {
            drainer.run(() -> assertTrue(AgentCollectionHooks.queueIsEmpty(
                    (java.util.Queue<Object>) AgentCollectionHooks.mapGet(jobs, "k"))));
            producer.run(() -> offerAndReadBack(jobs, "job-1"));
            drainer.run(() -> assertTrue("job-1".equals(AgentCollectionHooks.queuePoll(queue))));
            producer.run(() -> offerAndReadBack(jobs, "job-2"));
            drainer.run(() -> assertTrue(AgentCollectionHooks.mapRemove(jobs, "k", queue)));
        }
        NonAtomicConcurrentMapUpdateDetector.Report report = reportOf(context);
        assertFalse(report.hasIssues(), "the drainer took a job after its check, so the check no longer said "
                + "the queue was empty, and dropping it was a discard on purpose: " + report);
    }

    @Test
    @DisplayName("a poll typed BlockingQueue that returned a job withdraws the check as Queue.poll does (#2206 review)")
    @SuppressWarnings("unchecked")
    void aBlockingQueuePollThatFoundAJobWithdrawsTheCheck() throws Exception {
        AsyncTestContext context = newContext();
        Map<Object, Object> jobs = new ConcurrentHashMap<>();
        java.util.concurrent.BlockingQueue<Object> queue = new java.util.concurrent.LinkedBlockingQueue<>();
        jobs.put("k", queue);
        try (Role drainer = new Role("drainer", context); Role producer = new Role("producer", context)) {
            drainer.run(() -> assertTrue(AgentCollectionHooks.queueIsEmpty(
                    (java.util.Queue<Object>) AgentCollectionHooks.mapGet(jobs, "k"))));
            producer.run(() -> offerAndReadBack(jobs, "job-1"));
            drainer.run(() -> assertTrue("job-1".equals(AgentConcurrencyUtilHooks.poll(queue))));
            producer.run(() -> offerAndReadBack(jobs, "job-2"));
            drainer.run(() -> assertTrue(AgentCollectionHooks.mapRemove(jobs, "k", queue)));
        }
        NonAtomicConcurrentMapUpdateDetector.Report report = reportOf(context);
        assertFalse(report.hasIssues(), "the drainer took a job after its check, so dropping the queue was "
                + "a discard on purpose: " + report);
    }

    @Test
    @DisplayName("a woven peek that saw a job after the isEmpty() withdraws the check (#2115)")
    @SuppressWarnings("unchecked")
    void aPeekThatSawAJobWithdrawsTheCheck() throws Exception {
        AsyncTestContext context = newContext();
        Map<Object, Object> jobs = new ConcurrentHashMap<>();
        java.util.Queue<Object> queue = new java.util.concurrent.ConcurrentLinkedQueue<>();
        jobs.put("k", queue);
        try (Role drainer = new Role("drainer", context); Role producer = new Role("producer", context)) {
            drainer.run(() -> assertTrue(AgentCollectionHooks.queueIsEmpty(
                    (java.util.Queue<Object>) AgentCollectionHooks.mapGet(jobs, "k"))));
            producer.run(() -> offerAndReadBack(jobs, "job-1"));
            drainer.run(() -> {
                assertTrue("job-1".equals(AgentCollectionHooks.queuePeek(queue)));
                assertTrue(AgentCollectionHooks.mapRemove(jobs, "k", queue));
            });
        }
        NonAtomicConcurrentMapUpdateDetector.Report report = reportOf(context);
        assertFalse(report.hasIssues(), "the drainer saw job-1 and dropped the queue anyway: " + report);
    }

    // ---- #1955: an add is numbered before it stores ----

    /** A set whose gated add, once armed, holds after storing until {@code release} opens. */
    private static final class HeldAddSet extends java.util.concurrent.CopyOnWriteArraySet<Object> {
        private static final long serialVersionUID = 1L;
        transient volatile boolean armed;
        final transient CountDownLatch stored = new CountDownLatch(1);
        final transient CountDownLatch release = new CountDownLatch(1);

        @Override
        public boolean add(Object e) {
            boolean added = super.add(e);
            if (armed) {
                stored.countDown();
                await(release);
            }
            return added;
        }

        @Override
        public boolean equals(Object o) {
            return super.equals(o);
        }

        @Override
        public int hashCode() {
            return super.hashCode();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "the other thread never arrived");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("a member re-added inside a removal, after its thread's last read, is not reported as lost (#1955)")
    void aReAddStoredBeforeItWasNumberedIsNotALostMember() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> rooms = new ConcurrentHashMap<>();
        HeldAddSet room = new HeldAddSet();
        rooms.put("lobby", room);
        CountDownLatch rejoinRead = new CountDownLatch(1);
        CountDownLatch compared = new CountDownLatch(1);
        // Equal to every empty set, like Collections.emptySet(); once it has answered, it lets the
        // member's re-add store and waits until it has.
        java.util.Set<Object> empty = new java.util.AbstractSet<>() {
            @Override
            public java.util.Iterator<Object> iterator() {
                return Collections.emptyIterator();
            }

            @Override
            public int size() {
                return 0;
            }

            @Override
            public boolean equals(Object o) {
                boolean equal = super.equals(o);
                if (equal) {
                    compared.countDown();
                    await(room.stored);
                }
                return equal;
            }

            @Override
            public int hashCode() {
                return 0;
            }
        };
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread member = new Thread(() -> {
            AsyncTestContext.install(context);
            try {
                Object set = AgentCollectionHooks.mapGet(rooms, "lobby");
                AgentCollectionHooks.collectionAdd(room, "m");
                assertTrue(AgentCollectionHooks.mapGet(rooms, "lobby") == set, "joined and confirmed");
                room.remove("m");                           // left
                AgentCollectionHooks.mapGet(rooms, "lobby"); // rejoins: its last read of the set
                room.armed = true;
                rejoinRead.countDown();
                await(compared);
                AgentCollectionHooks.collectionAdd(room, "m"); // stored inside the removal
            } catch (Throwable e) { // NOPMD AvoidCatchingThrowable - rethrown on the test thread
                failure.set(e);
            } finally {
                AsyncTestContext.uninstall();
            }
        }, "member");
        Thread remover = new Thread(() -> {
            AsyncTestContext.install(context);
            try {
                await(rejoinRead);
                assertTrue(AgentCollectionHooks.mapRemove(rooms, "lobby", empty), "compared empty");
            } catch (Throwable e) { // NOPMD AvoidCatchingThrowable - rethrown on the test thread
                failure.set(e);
            } finally {
                room.release.countDown();
                AsyncTestContext.uninstall();
            }
        }, "remover");
        member.start();
        remover.start();
        member.join();
        remover.join();
        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }
        assertTrue(room.contains("m"), "the re-add went into the unlinked set");
        String text = reportOf(context).toString();
        assertFalse(text.contains("member(s) lost ("),
                "the re-add came after the member's last read, so nothing confirmed it mapped: " + text);
        assertTrue(text.contains("1 member(s) lost unless rechecked ('m' added by thread 'member'"),
                "the re-add went into the unlinked set and the member never read the room again (#2101): " + text);
    }

    @Test
    @DisplayName("an add inside a removal whose thread then finds the key gone and rejoins is not lost (#2101)")
    void anAddWhoseThreadFindsTheKeyGoneAndRejoinsIsNotLost() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> rooms = new ConcurrentHashMap<>();
        HeldAddSet room = new HeldAddSet();
        rooms.put("lobby", room);
        CountDownLatch rejoinRead = new CountDownLatch(1);
        CountDownLatch compared = new CountDownLatch(1);
        // Equal to every empty set, like Collections.emptySet(); once it has answered, it lets the
        // member's re-add store and waits until it has.
        java.util.Set<Object> empty = new java.util.AbstractSet<>() {
            @Override
            public java.util.Iterator<Object> iterator() {
                return Collections.emptyIterator();
            }

            @Override
            public int size() {
                return 0;
            }

            @Override
            public boolean equals(Object o) {
                boolean equal = super.equals(o);
                if (equal) {
                    compared.countDown();
                    await(room.stored);
                }
                return equal;
            }

            @Override
            public int hashCode() {
                return 0;
            }
        };
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread member = new Thread(() -> {
            AsyncTestContext.install(context);
            try {
                Object set = AgentCollectionHooks.mapGet(rooms, "lobby");
                AgentCollectionHooks.collectionAdd(room, "m");
                assertTrue(AgentCollectionHooks.mapGet(rooms, "lobby") == set, "joined and confirmed");
                room.remove("m");                           // left
                AgentCollectionHooks.mapGet(rooms, "lobby"); // rejoins: its last read of the set
                room.armed = true;
                rejoinRead.countDown();
                await(compared);
                AgentCollectionHooks.collectionAdd(room, "m"); // stored inside the removal
                assertNull(AgentCollectionHooks.mapGet(rooms, "lobby"), "the recheck finds the room gone");
                Object again = AgentCollectionHooks.mapComputeIfAbsent(rooms, "lobby",
                        k -> java.util.concurrent.ConcurrentHashMap.newKeySet());
                @SuppressWarnings("unchecked")
                java.util.Collection<Object> rejoined = (java.util.Collection<Object>) again;
                AgentCollectionHooks.collectionAdd(rejoined, "m"); // and rejoins
            } catch (Throwable e) { // NOPMD AvoidCatchingThrowable - rethrown on the test thread
                failure.set(e);
            } finally {
                AsyncTestContext.uninstall();
            }
        }, "member");
        Thread remover = new Thread(() -> {
            AsyncTestContext.install(context);
            try {
                await(rejoinRead);
                assertTrue(AgentCollectionHooks.mapRemove(rooms, "lobby", empty), "compared empty");
            } catch (Throwable e) { // NOPMD AvoidCatchingThrowable - rethrown on the test thread
                failure.set(e);
            } finally {
                room.release.countDown();
                AsyncTestContext.uninstall();
            }
        }, "remover");
        member.start();
        remover.start();
        member.join();
        remover.join();
        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }
        assertTrue(room.contains("m"), "the re-add went into the unlinked set");
        assertFalse(reportOf(context).hasIssues(),
                () -> "the member found the room gone after its add and joined it again, as a retrying join does: "
                        + reportOf(context));
    }

    /**
     * A join lost through the hooks alone (#1955): the joiner reads the room with {@code firstRead},
     * the remover's {@code remove(room, empty)} compares the set as empty, and inside that removal
     * the joiner adds and reads the room back, still mapped.
     */
    private static NonAtomicConcurrentMapUpdateDetector.Report lostJoinThroughTheHooks(
            java.util.function.Function<Map<Object, Object>, Object> firstRead) throws InterruptedException {
        return lostJoinThroughTheHooks(firstRead, AgentCollectionHooks::collectionAdd);
    }

    /**
     * {@link #lostJoinThroughTheHooks(java.util.function.Function)} with the joiner's add made by
     * {@code add}, a woven hook other than {@code Collection.add} (#2102).
     */
    private static NonAtomicConcurrentMapUpdateDetector.Report lostJoinThroughTheHooks(
            java.util.function.Function<Map<Object, Object>, Object> firstRead,
            java.util.function.BiConsumer<java.util.Collection<Object>, Object> add) throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> rooms = new ConcurrentHashMap<>();
        CountDownLatch read = new CountDownLatch(1);
        CountDownLatch compared = new CountDownLatch(1);
        CountDownLatch joined = new CountDownLatch(1);
        java.util.Set<Object> empty = new java.util.AbstractSet<>() {
            @Override
            public java.util.Iterator<Object> iterator() {
                return Collections.emptyIterator();
            }

            @Override
            public int size() {
                return 0;
            }

            @Override
            public boolean equals(Object o) {
                // Any empty collection, as a queue or list is never equal to a set (#2102).
                boolean equal = o instanceof java.util.Collection<?> c && c.isEmpty();
                if (equal) {
                    compared.countDown();
                    await(joined);
                }
                return equal;
            }

            @Override
            public int hashCode() {
                return 0;
            }
        };
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread joiner = new Thread(() -> {
            AsyncTestContext.install(context);
            try {
                @SuppressWarnings("unchecked")
                java.util.Collection<Object> set = (java.util.Collection<Object>) firstRead.apply(rooms);
                read.countDown();
                await(compared);
                add.accept(set, "j");
                assertTrue(AgentCollectionHooks.mapGet(rooms, "lobby") == set, "read back, still mapped");
            } catch (Throwable e) { // NOPMD AvoidCatchingThrowable - rethrown on the test thread
                failure.set(e);
            } finally {
                joined.countDown();
                AsyncTestContext.uninstall();
            }
        }, "joiner");
        Thread remover = new Thread(() -> {
            AsyncTestContext.install(context);
            try {
                await(read);
                assertTrue(AgentCollectionHooks.mapRemove(rooms, "lobby", empty), "compared empty");
            } catch (Throwable e) { // NOPMD AvoidCatchingThrowable - rethrown on the test thread
                failure.set(e);
            } finally {
                AsyncTestContext.uninstall();
            }
        }, "remover");
        joiner.start();
        remover.start();
        joiner.join();
        remover.join();
        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }
        return reportOf(context);
    }

    /** A room read with {@code get}, first put in as {@code fresh}. */
    private static java.util.function.Function<Map<Object, Object>, Object> roomOf(java.util.Collection<Object> fresh) {
        return rooms -> {
            rooms.put("lobby", fresh);
            return AgentCollectionHooks.mapGet(rooms, "lobby");
        };
    }

    @Test
    @DisplayName("a join offered into a queue-valued room is reported lost (#2102)")
    void aJoinOfferedIntoAQueueIsReportedLost() throws InterruptedException {
        var report = lostJoinThroughTheHooks(roomOf(new java.util.concurrent.ConcurrentLinkedQueue<>()),
                (room, member) -> AgentCollectionHooks.queueOffer((java.util.Queue<Object>) room, member));
        assertTrue(report.toString().contains("key 'lobby': 1 member(s) lost ("), report::toString);
    }

    @Test
    @DisplayName("a join added to a queue-valued room with Collection.add is reported lost (#2102)")
    void aJoinAddedToAQueueIsReportedLost() throws InterruptedException {
        var report = lostJoinThroughTheHooks(roomOf(new java.util.concurrent.LinkedBlockingQueue<>()),
                AgentCollectionHooks::collectionAdd);
        assertTrue(report.toString().contains("key 'lobby': 1 member(s) lost ("), report::toString);
    }

    @Test
    @DisplayName("a join added at either end of a deque-valued room is reported lost (#2102)")
    void aJoinAddedToADequeIsReportedLost() throws InterruptedException {
        Map<String, java.util.function.BiConsumer<java.util.Deque<Object>, Object>> ends = new java.util.LinkedHashMap<>();
        ends.put("addFirst", AgentCollectionHooks::dequeAddFirst);
        ends.put("addLast", AgentCollectionHooks::dequeAddLast);
        ends.put("push", AgentCollectionHooks::dequePush);
        ends.put("offerFirst", (d, m) -> AgentCollectionHooks.dequeOfferFirst(d, m));
        ends.put("offerLast", (d, m) -> AgentCollectionHooks.dequeOfferLast(d, m));
        for (var end : ends.entrySet()) {
            var report = lostJoinThroughTheHooks(roomOf(new java.util.concurrent.ConcurrentLinkedDeque<>()),
                    (room, member) -> end.getValue().accept((java.util.Deque<Object>) room, member));
            assertTrue(report.toString().contains("key 'lobby': 1 member(s) lost ("),
                    () -> end.getKey() + ": " + report);
        }
    }

    @Test
    @DisplayName("a join offered or put into a BlockingQueue-valued room is reported lost (#2102 review)")
    void aJoinOfferedIntoABlockingQueueIsReportedLost() throws InterruptedException {
        Map<String, java.util.function.BiConsumer<java.util.concurrent.BlockingQueue<Object>, Object>> adds =
                new java.util.LinkedHashMap<>();
        adds.put("offer", (q, m) -> AgentConcurrencyUtilHooks.offer(q, m));
        adds.put("put", (q, m) -> {
            try {
                AgentConcurrencyUtilHooks.put(q, m);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        for (var add : adds.entrySet()) {
            var report = lostJoinThroughTheHooks(roomOf(new java.util.concurrent.LinkedBlockingQueue<>()),
                    (room, member) -> add.getValue().accept((java.util.concurrent.BlockingQueue<Object>) room, member));
            assertTrue(report.toString().contains("key 'lobby': 1 member(s) lost ("),
                    () -> add.getKey() + ": " + report);
        }
    }

    @Test
    @DisplayName("a join made with addAll into a queue-valued room is reported lost (#2102 review)")
    void aJoinMadeWithAddAllIntoAQueueIsReportedLost() throws InterruptedException {
        // LinkedBlockingQueue inherits AbstractQueue.addAll, so the hook adds one by one (#806).
        for (java.util.Collection<Object> fresh : List.<java.util.Collection<Object>>of(
                new java.util.concurrent.LinkedBlockingQueue<>(), new java.util.concurrent.ConcurrentLinkedQueue<>())) {
            var report = lostJoinThroughTheHooks(roomOf(fresh),
                    (room, member) -> AgentCollectionHooks.collectionAddAll(room, List.of(member)));
            assertTrue(report.toString().contains("key 'lobby': 1 member(s) lost ("),
                    () -> fresh.getClass().getSimpleName() + ": " + report);
        }
    }

    @Test
    @DisplayName("addAll reads its source only for a collection held as a followed map's value (#2102 review)")
    void addAllLeavesTheSourceAloneWhereNothingIsFollowed() {
        AsyncTestContext context = newContext();
        java.util.concurrent.atomic.AtomicInteger iterated = new java.util.concurrent.atomic.AtomicInteger();
        java.util.Collection<Object> source = new java.util.AbstractCollection<>() {
            @Override
            public java.util.Iterator<Object> iterator() {
                iterated.incrementAndGet();
                return List.<Object>of("a").iterator();
            }

            @Override
            public int size() {
                return 1;
            }

            @Override
            public Object[] toArray() {
                return new Object[] {"a"};
            }
        };
        Map<Object, Object> rooms = new ConcurrentHashMap<>();
        AsyncTestContext.install(context);
        try {
            AgentCollectionHooks.mapGet(rooms, "nothing"); // the detector is live, but follows nothing
            AgentCollectionHooks.collectionAddAll(new java.util.ArrayList<>(), source);
        } finally {
            AsyncTestContext.uninstall();
        }
        assertEquals(0, iterated.get(), "ArrayList.addAll reads toArray only; numbering must not iterate it");
    }

    /** A list whose indexed add, once armed, holds after storing until {@code release} opens. */
    private static final class HeldAddList extends java.util.concurrent.CopyOnWriteArrayList<Object> {
        private static final long serialVersionUID = 1L;
        transient volatile boolean armed;
        final transient CountDownLatch stored = new CountDownLatch(1);
        final transient CountDownLatch release = new CountDownLatch(1);

        @Override
        public void add(int index, Object e) {
            super.add(index, e);
            if (armed) {
                stored.countDown();
                await(release);
            }
        }

        @Override
        public boolean equals(Object o) {
            return super.equals(o);
        }

        @Override
        public int hashCode() {
            return super.hashCode();
        }
    }

    @Test
    @DisplayName("a list join that finds the room gone after its insert and rejoins is not lost (#2102 twin)")
    void aListJoinThatFindsTheKeyGoneAndRejoinsIsNotLost() throws InterruptedException {
        AsyncTestContext context = newContext();
        Map<Object, Object> rooms = new ConcurrentHashMap<>();
        HeldAddList room = new HeldAddList();
        rooms.put("lobby", room);
        CountDownLatch read = new CountDownLatch(1);
        CountDownLatch compared = new CountDownLatch(1);
        java.util.Set<Object> empty = new java.util.AbstractSet<>() {
            @Override
            public java.util.Iterator<Object> iterator() {
                return Collections.emptyIterator();
            }

            @Override
            public int size() {
                return 0;
            }

            @Override
            public boolean equals(Object o) {
                boolean equal = o instanceof java.util.Collection<?> c && c.isEmpty();
                if (equal) {
                    compared.countDown();
                    await(room.stored);
                }
                return equal;
            }

            @Override
            public int hashCode() {
                return 0;
            }
        };
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread member = new Thread(() -> {
            AsyncTestContext.install(context);
            try {
                AgentCollectionHooks.mapGet(rooms, "lobby");
                room.armed = true;
                read.countDown();
                await(compared);
                AgentCollectionHooks.listAddAt(room, 0, "m"); // stored inside the removal
                assertNull(AgentCollectionHooks.mapGet(rooms, "lobby"), "the recheck finds the room gone");
                @SuppressWarnings("unchecked")
                List<Object> rejoined = (List<Object>) AgentCollectionHooks.mapComputeIfAbsent(rooms, "lobby",
                        k -> new java.util.concurrent.CopyOnWriteArrayList<>());
                AgentCollectionHooks.listAddAt(rejoined, 0, "m"); // and rejoins
            } catch (Throwable e) { // NOPMD AvoidCatchingThrowable - rethrown on the test thread
                failure.set(e);
            } finally {
                AsyncTestContext.uninstall();
            }
        }, "member");
        Thread remover = new Thread(() -> {
            AsyncTestContext.install(context);
            try {
                await(read);
                assertTrue(AgentCollectionHooks.mapRemove(rooms, "lobby", empty), "compared empty");
            } catch (Throwable e) { // NOPMD AvoidCatchingThrowable - rethrown on the test thread
                failure.set(e);
            } finally {
                room.release.countDown();
                AsyncTestContext.uninstall();
            }
        }, "remover");
        member.start();
        remover.start();
        member.join();
        remover.join();
        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }
        assertTrue(room.contains("m"), "the insert went into the unlinked list");
        assertFalse(reportOf(context).hasIssues(),
                () -> "the member found the room gone after its insert and joined again: " + reportOf(context));
    }

    @Test
    @DisplayName("a join made with addAll is reported lost (#2102)")
    void aJoinMadeWithAddAllIsReportedLost() throws InterruptedException {
        var report = lostJoinThroughTheHooks(roomOf(ConcurrentHashMap.newKeySet()),
                (room, member) -> AgentCollectionHooks.collectionAddAll(room, List.of(member)));
        assertTrue(report.toString().contains("key 'lobby': 1 member(s) lost ("), report::toString);
    }

    @Test
    @DisplayName("a join inserted into a list-valued room with add(index, e) is reported lost (#2102)")
    void aJoinInsertedIntoAListIsReportedLost() throws InterruptedException {
        var report = lostJoinThroughTheHooks(roomOf(new java.util.concurrent.CopyOnWriteArrayList<>()),
                (room, member) -> AgentCollectionHooks.listAddAt((List<Object>) room, 0, member));
        assertTrue(report.toString().contains("key 'lobby': 1 member(s) lost ("), report::toString);
    }

    @Test
    @DisplayName("a join whose set was read by get is reported lost to a remove(room, empty) (#1955)")
    void aJoinReadByGetIsReportedLost() throws InterruptedException {
        var report = lostJoinThroughTheHooks(rooms -> {
            rooms.put("lobby", ConcurrentHashMap.newKeySet());
            return AgentCollectionHooks.mapGet(rooms, "lobby");
        });
        assertTrue(report.toString().contains("key 'lobby': 1 member(s) lost ("), report::toString);
    }

    @Test
    @DisplayName("a join whose set went in by putIfAbsent is reported lost (#1955)")
    void aJoinThatCreatedTheSetWithPutIfAbsentIsReportedLost() throws InterruptedException {
        var report = lostJoinThroughTheHooks(rooms -> {
            java.util.Set<Object> fresh = ConcurrentHashMap.newKeySet();
            assertNull(AgentCollectionHooks.mapPutIfAbsent(rooms, "lobby", fresh));
            return fresh;
        });
        assertTrue(report.toString().contains("key 'lobby': 1 member(s) lost ("), report::toString);
    }

    @Test
    @DisplayName("a join whose set came from computeIfAbsent is reported lost (#1955)")
    void aJoinThatCreatedTheSetWithComputeIfAbsentIsReportedLost() throws InterruptedException {
        var report = lostJoinThroughTheHooks(rooms ->
                AgentCollectionHooks.mapComputeIfAbsent(rooms, "lobby", k -> ConcurrentHashMap.newKeySet()));
        assertTrue(report.toString().contains("key 'lobby': 1 member(s) lost ("), report::toString);
    }

    /** A set whose equals, once it finds an equal, runs {@code gate}; the compare a removal makes. */
    private static final class GatedSet extends java.util.concurrent.CopyOnWriteArraySet<Object> {
        private static final long serialVersionUID = 1L;
        private final transient Runnable gate;

        GatedSet(Runnable gate) {
            this.gate = gate;
        }

        @Override
        public boolean equals(Object o) {
            boolean equal = super.equals(o);
            if (equal) {
                gate.run();
            }
            return equal;
        }

        @Override
        public int hashCode() {
            return super.hashCode();
        }
    }

    /**
     * A join lost with no recheck (#2101) on {@code rooms} (#2103): the joiner reads the room, the
     * remover's {@code remove(room, empty)} compares the set as empty, and inside that removal the
     * joiner adds and never reads the room again. On a map that removes under its own monitor this
     * is the only shape that loses a member: a read-back waits for the removal and finds it gone.
     */
    private static NonAtomicConcurrentMapUpdateDetector.Report lostJoinWithoutRecheck(Map<Object, Object> rooms)
            throws InterruptedException {
        AsyncTestContext context = newContext();
        CountDownLatch read = new CountDownLatch(1);
        CountDownLatch compared = new CountDownLatch(1);
        CountDownLatch joined = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean gated = new java.util.concurrent.atomic.AtomicBoolean();
        // A Hashtable compares live.equals(passed), a HashMap or ConcurrentHashMap passed.equals(live).
        Runnable gate = () -> {
            if (gated.compareAndSet(false, true)) {
                compared.countDown();
                await(joined);
            }
        };
        rooms.put("lobby", new GatedSet(gate));
        GatedSet empty = new GatedSet(gate);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread joiner = new Thread(() -> {
            AsyncTestContext.install(context);
            try {
                @SuppressWarnings("unchecked")
                java.util.Collection<Object> set = (java.util.Collection<Object>) AgentCollectionHooks.mapGet(rooms, "lobby");
                read.countDown();
                await(compared);
                AgentCollectionHooks.collectionAdd(set, "j");
            } catch (Throwable e) { // NOPMD AvoidCatchingThrowable - rethrown on the test thread
                failure.set(e);
            } finally {
                joined.countDown();
                AsyncTestContext.uninstall();
            }
        }, "joiner");
        Thread remover = new Thread(() -> {
            AsyncTestContext.install(context);
            try {
                await(read);
                assertTrue(AgentCollectionHooks.mapRemove(rooms, "lobby", empty), "compared empty");
            } catch (Throwable e) { // NOPMD AvoidCatchingThrowable - rethrown on the test thread
                failure.set(e);
            } finally {
                AsyncTestContext.uninstall();
            }
        }, "remover");
        joiner.start();
        remover.start();
        joiner.join();
        remover.join();
        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }
        return reportOf(context);
    }

    @Test
    @DisplayName("a join lost from a Hashtable-held set is reported (#2103)")
    void aJoinLostFromAHashtableIsReported() throws InterruptedException {
        // A Hashtable's get changes nothing, so the read before the removal is as safe as on a
        // ConcurrentHashMap; it is taken under the table's monitor, with the removal.
        var report = lostJoinWithoutRecheck(new java.util.Hashtable<>());
        assertTrue(report.toString().contains("1 member(s) lost unless rechecked ('j' added by thread 'joiner'"),
                report::toString);
    }

    /** A key whose hashCode notes whether a {@code mapRemove} frame holds {@code monitor} when a map hashes it. */
    private static final class ProbingKey {
        private final Object monitor;
        volatile boolean heldByTheHook;

        ProbingKey(Object monitor) {
            this.monitor = monitor;
        }

        @Override
        public int hashCode() {
            java.lang.management.ThreadInfo info = java.lang.management.ManagementFactory.getThreadMXBean()
                    .getThreadInfo(new long[] {Thread.currentThread().threadId()}, true, false)[0];
            for (java.lang.management.MonitorInfo locked : info.getLockedMonitors()) {
                if (locked.getIdentityHashCode() == System.identityHashCode(monitor)
                        && "mapRemove".equals(locked.getLockedStackFrame().getMethodName())) {
                    heldByTheHook = true;
                }
            }
            return 7;
        }

        @Override
        public boolean equals(Object o) {
            return this == o;
        }
    }

    @Test
    @DisplayName("the read before a conditional removal on a Hashtable is made under its monitor (#2103 review)")
    void theReadBeforeARemovalFromAHashtableHoldsItsMonitor() {
        AsyncTestContext context = newContext();
        AsyncTestContext.install(context);
        try {
            Map<Object, Object> followed = new ConcurrentHashMap<>();
            followed.put("seen", ConcurrentHashMap.newKeySet());
            AgentCollectionHooks.mapGet(followed, "seen"); // the detector follows a collection now
            java.util.Hashtable<Object, Object> table = new java.util.Hashtable<>();
            ProbingKey key = new ProbingKey(table);
            table.put(key, ConcurrentHashMap.newKeySet());
            assertSame(table, NonAtomicConcurrentMapUpdateDetector.removalMonitorOf(table));
            assertTrue(AgentCollectionHooks.mapRemove(table, key, Collections.emptySet()));
            assertTrue(key.heldByTheHook, "the hook holds the table across its read and the removal");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("an offer between a woven isEmpty() and remove(key, sameQueue) on a Hashtable is reported (#2103 review)")
    @SuppressWarnings("unchecked")
    void anOfferBetweenIsEmptyAndRemoveOnAHashtableIsReported() throws Exception {
        AsyncTestContext context = newContext();
        Map<Object, Object> jobs = new java.util.Hashtable<>();
        java.util.Queue<Object> queue = new java.util.concurrent.ConcurrentLinkedQueue<>();
        jobs.put("k", queue);
        try (Role drainer = new Role("drainer", context); Role producer = new Role("producer", context)) {
            drainer.run(() -> assertTrue(AgentCollectionHooks.queueIsEmpty(
                    (java.util.Queue<Object>) AgentCollectionHooks.mapGet(jobs, "k"))));
            producer.run(() -> offerAndReadBack(jobs, "job-1"));
            drainer.run(() -> assertTrue(AgentCollectionHooks.mapRemove(jobs, "k", queue)));
        }
        String report = reportOf(context).toString();
        assertTrue(report.contains("key 'k': 1 member(s) lost ("),
                "the producer read the queue back still mapped, and the drop still lost its job: " + report);
    }

    /** A Hashtable of the user's, whose get may do anything. */
    private static final class CountingHashtable extends java.util.Hashtable<Object, Object> {
        private static final long serialVersionUID = 1L;
        final transient java.util.concurrent.atomic.AtomicInteger gets = new java.util.concurrent.atomic.AtomicInteger();

        @Override
        public synchronized Object get(Object key) {
            gets.incrementAndGet();
            return super.get(key);
        }

        @Override
        public synchronized boolean equals(Object o) {
            return super.equals(o);
        }

        @Override
        public synchronized int hashCode() {
            return super.hashCode();
        }
    }

    @Test
    @DisplayName("a conditional removal on a Hashtable subclass makes no extra get (#2103)")
    void aHashtableSubclassGetsNoExtraRead() {
        AsyncTestContext context = newContext();
        AsyncTestContext.install(context);
        try {
            Map<Object, Object> followed = new ConcurrentHashMap<>();
            followed.put("seen", ConcurrentHashMap.newKeySet());
            AgentCollectionHooks.mapGet(followed, "seen"); // the detector follows a collection now
            CountingHashtable rooms = new CountingHashtable();
            rooms.put("lobby", ConcurrentHashMap.newKeySet());
            assertTrue(AgentCollectionHooks.mapRemove(rooms, "lobby", Collections.emptySet()));
            assertEquals(0, rooms.gets.get(), "only the JDK's own Hashtable is read first");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    /**
     * A loader misses {@code key} and stores after {@code other} ran on a second thread, the order a
     * cache is left stale by (#1945).
     */
    private static NonAtomicConcurrentMapUpdateDetector.Report writeBackAround(
            Map<Object, Object> cache, Runnable other, Runnable afterwards) throws InterruptedException {
        AsyncTestContext context = newContext();
        java.util.concurrent.atomic.AtomicInteger roles = new java.util.concurrent.atomic.AtomicInteger();
        together(context, meet -> {
            boolean loads = roles.getAndIncrement() == 0;
            if (loads) {
                AgentCollectionHooks.mapGet(cache, "user-1");
            }
            meet.run();
            if (!loads) {
                other.run();
            }
            meet.run();
            if (loads) {
                afterwards.run();
            }
        });
        return reportOf(context);
    }

    private static boolean staleWriteBack(NonAtomicConcurrentMapUpdateDetector.Report report) {
        return report.violations.stream().anyMatch(v -> v.startsWith("Stale write-back"));
    }

    @Test
    @DisplayName("a value put back after another thread's remove of the missed key is reported (#1945)")
    void aPutOverAnInvalidationThatFoundNothingIsReported() throws InterruptedException {
        for (Map<Object, Object> cache : List.of(new ConcurrentHashMap<>(), new HashMap<>())) {
            NonAtomicConcurrentMapUpdateDetector.Report report = writeBackAround(cache,
                    () -> AgentCollectionHooks.mapRemove(cache, "user-1"),
                    () -> AgentCollectionHooks.mapPut(cache, "user-1", "old"));
            assertTrue(staleWriteBack(report), "miss, remove by another thread, put: " + report);
            int at = report.violations.indexOf(report.violations.stream()
                    .filter(v -> v.startsWith("Stale write-back")).findFirst().orElseThrow());
            assertTrue(report.violations.get(at).contains("'user-1'"), report.violations.get(at));
            assertEquals(TrustTier.PROMPT, report.grades().get(at).tier(),
                    "the order was seen; when the value was read was not");
        }
    }

    @Test
    @DisplayName("a value put back, or offered with putIfAbsent, after another thread's clear is reported (#1945)")
    void aPutOverAClearIsReported() throws InterruptedException {
        Map<Object, Object> cache = new ConcurrentHashMap<>();
        assertTrue(staleWriteBack(writeBackAround(cache, () -> AgentCollectionHooks.mapClear(cache),
                () -> AgentCollectionHooks.mapPut(cache, "user-1", "old"))), "put after a clear");
        Map<Object, Object> offered = new ConcurrentHashMap<>();
        assertTrue(staleWriteBack(writeBackAround(offered, () -> AgentCollectionHooks.mapClear(offered),
                () -> AgentCollectionHooks.mapPutIfAbsent(offered, "user-1", "old"))),
                "putIfAbsent stores as well once the map is empty, so it does not help here");
    }

    @Test
    @DisplayName("an anonymous map is named by its class and a few threads stand for many (#1945)")
    void aLongRunReadsWell() throws Exception {
        Map<Object, Object> lru = new java.util.LinkedHashMap<>(16, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<Object, Object> eldest) {
                return size() > 100;
            }
        };
        assertNamedAndShort(lru, "LinkedHashMap@");
        assertNamedAndShort(new ConcurrentHashMap<>() {
            private static final long serialVersionUID = 1L;
        }, "ConcurrentHashMap@");
    }

    private static void assertNamedAndShort(Map<Object, Object> lru, String name) throws Exception {
        AsyncTestContext context = newContext();
        for (int i = 0; i < 8; i++) {
            String key = "user-" + i;
            try (Role loader = new Role("loader-" + i, context); Role clearer = new Role("clearer-" + i, context)) {
                loader.run(() -> AgentCollectionHooks.mapGet(lru, key));
                clearer.run(() -> AgentCollectionHooks.mapClear(lru));
                loader.run(() -> AgentCollectionHooks.mapPut(lru, key, "old"));
            }
        }
        String finding = reportOf(context).violations.stream()
                .filter(v -> v.startsWith("Stale write-back")).findFirst().orElseThrow();
        assertTrue(finding.startsWith("Stale write-back on " + name), finding);
        assertTrue(finding.contains("8 time(s)"), finding);
        assertEquals(5, finding.split("loader-", -1).length - 1, finding);
        assertEquals(5, finding.split("clearer-", -1).length - 1, finding);
    }

    @Test
    @DisplayName("misses in other maps during the load do not make the detector forget the first (#1945)")
    void missesInOtherMapsDuringTheLoadChangeNothing() throws InterruptedException {
        Map<Object, Object> cache = new ConcurrentHashMap<>();
        assertTrue(staleWriteBack(writeBackAround(cache, () -> AgentCollectionHooks.mapClear(cache), () -> {
            for (int i = 0; i < 50; i++) { // a query looks in many maps of its own: MyBatis's does
                AgentCollectionHooks.mapGet(new HashMap<>(), "setting-" + i);
            }
            AgentCollectionHooks.mapPut(cache, "user-1", "old");
        })));
    }

    @Test
    @DisplayName("a load that looks again after the invalidation is silent (#1945)")
    void aLoadStartedAfterTheInvalidationIsSilent() throws InterruptedException {
        Map<Object, Object> cache = new ConcurrentHashMap<>();
        assertFalse(staleWriteBack(writeBackAround(cache, () -> AgentCollectionHooks.mapClear(cache), () -> {
            AgentCollectionHooks.mapGet(cache, "user-1");
            AgentCollectionHooks.mapPut(cache, "user-1", "new");
        })), "the value put was loaded after the clear");
        Map<Object, Object> computed = new ConcurrentHashMap<>();
        assertFalse(staleWriteBack(writeBackAround(computed, () -> AgentCollectionHooks.mapRemove(computed, "user-1"),
                () -> AgentCollectionHooks.mapComputeIfAbsent(computed, "user-1", k -> "new"))),
                "computeIfAbsent loads inside the call, which is the fix");
    }

    @Test
    @DisplayName("a loader that saw the new value before it put is silent (#1945)")
    void aPutAfterReadingTheNewValueIsSilent() throws InterruptedException {
        for (Map<Object, Object> cache : List.of(new ConcurrentHashMap<>(), new HashMap<>())) {
            Runnable replace = () -> {
                AgentCollectionHooks.mapClear(cache);
                AgentCollectionHooks.mapPut(cache, "user-1", "new");
            };
            for (Runnable sees : List.<Runnable>of(
                    () -> AgentCollectionHooks.mapGet(cache, "user-1"),
                    () -> AgentCollectionHooks.mapContainsKey(cache, "user-1"),
                    () -> AgentCollectionHooks.mapGetOrDefault(cache, "user-1", "none"),
                    () -> AgentCollectionHooks.mapPutAll(cache, Map.of("user-1", "newest")),
                    () -> AgentCollectionHooks.mapRemove(cache, "user-1"),
                    () -> AgentCollectionHooks.mapPutIfAbsent(cache, "user-1", "old"),
                    () -> AgentCollectionHooks.mapComputeIfAbsent(cache, "user-1", k -> "old"),
                    () -> AgentCollectionHooks.mapMerge(cache, "user-1", "old", (a, b) -> a))) {
                cache.clear();
                assertFalse(staleWriteBack(writeBackAround(cache, replace, () -> {
                    sees.run();
                    AgentCollectionHooks.mapPut(cache, "user-1", "newer");
                })), "the put follows a look at the value the invalidation left: " + cache.getClass());
            }
        }
    }

    @Test
    @DisplayName("a clear right after size() bounds the map and is silent (#1945)")
    void aClearThatBoundsTheMapIsSilent() throws InterruptedException {
        Map<Object, Object> memo = new ConcurrentHashMap<>();
        assertFalse(staleWriteBack(writeBackAround(memo, () -> {
            if (AgentCollectionHooks.mapSize(memo) >= 0) {
                AgentCollectionHooks.mapClear(memo);
            }
        }, () -> AgentCollectionHooks.mapPut(memo, "user-1", "pure"))));
        Map<Object, Object> cache = new ConcurrentHashMap<>();
        assertTrue(staleWriteBack(writeBackAround(cache, () -> {
            AgentCollectionHooks.mapSize(cache);
            AgentCollectionHooks.mapGet(cache, "user-2");
            AgentCollectionHooks.mapClear(cache);
        }, () -> AgentCollectionHooks.mapPut(cache, "user-1", "old"))), "a size asked earlier decides nothing");
    }

    /** A key a sorted map orders by {@code id}, whose own equality must not be asked. */
    private record Hostile(String id) {
        @Override
        public int hashCode() {
            throw new IllegalStateException("a sorted map never asks");
        }

        @Override
        public boolean equals(Object o) {
            throw new IllegalStateException("a sorted map never asks");
        }
    }

    @Test
    @DisplayName("a key's own equals and hashCode are not called for a map that does not call them (#1945)")
    void aKeysOwnEqualityIsNotAskedForAMapThatDoesNotAskIt() throws InterruptedException {
        Hostile key = new Hostile("a");
        Hostile twin = new Hostile("a");
        Map<Object, Object> sorted = new java.util.concurrent.ConcurrentSkipListMap<>(
                java.util.Comparator.comparing(k -> ((Hostile) k).id()));
        AsyncTestContext context = newContext();
        java.util.concurrent.atomic.AtomicInteger roles = new java.util.concurrent.atomic.AtomicInteger();
        together(context, meet -> {
            boolean loads = roles.getAndIncrement() == 0;
            if (loads) {
                AsyncTestContext.nonAtomicConcurrentMapUpdateDetector().agentMissed(sorted, twin);
                AsyncTestContext.nonAtomicConcurrentMapUpdateDetector().agentMissed(sorted, key);
            }
            meet.run();
            if (!loads) {
                AgentCollectionHooks.mapRemove(new java.util.TreeMap<>(
                        java.util.Comparator.comparing(k -> ((Hostile) k).id())), key);
                AsyncTestContext.nonAtomicConcurrentMapUpdateDetector().agentInvalidated(sorted, key, false,
                        AsyncTestContext.nonAtomicConcurrentMapUpdateDetector().agentPosition());
            }
            meet.run();
            if (loads) {
                AsyncTestContext.nonAtomicConcurrentMapUpdateDetector().agentStored(sorted, key,
                        AsyncTestContext.nonAtomicConcurrentMapUpdateDetector().agentNow());
            }
        });
    }

    @Test
    @DisplayName("an IdentityHashMap of keys that contain each other is walked as before (#1945)")
    void cyclicKeysOfAnIdentityMapAreNotHashed() {
        List<Object> p = new ArrayList<>();
        List<Object> q = new ArrayList<>();
        p.add(q);
        q.add(p);
        AsyncTestContext context = newContext();
        AsyncTestContext.install(context);
        try {
            Map<Object, Object> visited = new java.util.IdentityHashMap<>();
            assertNull(AgentCollectionHooks.mapGet(visited, p));
            assertNull(AgentCollectionHooks.mapGet(visited, q));
            assertNull(AgentCollectionHooks.mapRemove(visited, p));
            assertNull(AgentCollectionHooks.mapPut(visited, q, "seen"));
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    /** A key whose {@code equals} casts without asking, as hand-written ones do. */
    private record Casting(int hash) {
        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            return ((Casting) o).hash == hash;
        }
    }

    @Test
    @DisplayName("a key's equals that throws on another absent key stays inside the detector (#1945)")
    void anEqualsThatThrowsIsNotTheProgramsToSee() {
        AsyncTestContext context = newContext();
        AsyncTestContext.install(context);
        try {
            Map<Object, Object> empty = new HashMap<>();
            assertNull(AgentCollectionHooks.mapGet(empty, new Casting(7)));
            assertNull(AgentCollectionHooks.mapGet(empty, 7));
            assertNull(AgentCollectionHooks.mapGet(empty, new Casting(7)));
            assertNull(AgentCollectionHooks.mapRemove(empty, 7));
            assertNull(AgentCollectionHooks.mapRemove(empty, new Casting(7)));
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("an invalidation that returned after the store left nothing stale (#1945)")
    void aClearAfterTheStoreIsSilent() throws Exception {
        AsyncTestContext context = newContext();
        java.util.concurrent.atomic.AtomicReference<Runnable> afterTheStore = new AtomicReference<>();
        Map<Object, Object> cache = new ConcurrentHashMap<>() {
            private static final long serialVersionUID = 1L;

            @Override
            public Object putIfAbsent(Object key, Object value) {
                Object present = super.putIfAbsent(key, value);
                afterTheStore.get().run(); // before the hook sees the call return
                return present;
            }
        };
        try (Role loader = new Role("loader", context); Role clearer = new Role("clearer", context)) {
            afterTheStore.set(() -> {
                try {
                    clearer.run(() -> AgentCollectionHooks.mapClear(cache));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            loader.run(() -> AgentCollectionHooks.mapGet(cache, "user-1"));
            loader.run(() -> AgentCollectionHooks.mapPutIfAbsent(cache, "user-1", "loaded"));
        }
        assertTrue(cache.isEmpty(), "the clear came last");
        assertFalse(staleWriteBack(reportOf(context)));
    }

    @Test
    @DisplayName("a missed WeakHashMap key is not kept alive (#1945)")
    void aMissedKeyOfAWeakMapIsNotKeptAlive() throws InterruptedException {
        AsyncTestContext context = newContext();
        AsyncTestContext.install(context);
        try {
            Map<Object, Object> weak = new java.util.WeakHashMap<>();
            java.lang.ref.WeakReference<Object> key = missedIn(weak);
            for (int i = 0; i < 100 && key.get() != null; i++) {
                System.gc();
                Thread.sleep(10);
            }
            assertNull(key.get(), "the detector's memory of the miss keeps the key");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    private static java.lang.ref.WeakReference<Object> missedIn(Map<Object, Object> map) {
        Object key = new Object();
        AgentCollectionHooks.mapGet(map, key);
        return new java.lang.ref.WeakReference<>(key);
    }

    @Test
    @DisplayName("an equal key built anew is the same key of a hashing map (#1945)")
    void anEqualKeyIsTheSameKeyOfAHashMap() throws InterruptedException {
        record Id(String table, long row) { }
        Map<Object, Object> cache = new ConcurrentHashMap<>();
        AsyncTestContext context = newContext();
        java.util.concurrent.atomic.AtomicInteger roles = new java.util.concurrent.atomic.AtomicInteger();
        together(context, meet -> {
            boolean loads = roles.getAndIncrement() == 0;
            if (loads) {
                AgentCollectionHooks.mapGet(cache, new Id("user", 1));
            }
            meet.run();
            if (!loads) {
                AgentCollectionHooks.mapRemove(cache, new Id("user", 1));
            }
            meet.run();
            if (loads) {
                AgentCollectionHooks.mapPut(cache, new Id("user", 1), "old");
            }
        });
        assertTrue(staleWriteBack(reportOf(context)));
    }

    @Test
    @DisplayName("an eviction, another key's removal and the loader's own removal are silent (#1945)")
    void whatInvalidatesNothingUnderWayIsSilent() throws InterruptedException {
        Map<Object, Object> evicting = new ConcurrentHashMap<>();
        assertFalse(staleWriteBack(writeBackAround(evicting, () -> {
            AgentCollectionHooks.mapPut(evicting, "user-1", "theirs");
            AgentCollectionHooks.mapRemove(evicting, "user-1");
        }, () -> AgentCollectionHooks.mapPut(evicting, "user-1", "mine"))), "the removal found an entry");
        Map<Object, Object> other = new ConcurrentHashMap<>();
        assertFalse(staleWriteBack(writeBackAround(other, () -> AgentCollectionHooks.mapRemove(other, "user-2"),
                () -> AgentCollectionHooks.mapPut(other, "user-1", "mine"))), "another key");
        Map<Object, Object> own = new ConcurrentHashMap<>();
        assertFalse(staleWriteBack(writeBackAround(own, () -> { }, () -> {
            AgentCollectionHooks.mapRemove(own, "user-1");
            AgentCollectionHooks.mapPut(own, "user-1", "mine");
        })), "the loader removed the key itself");
    }

    /** A concurrent map outside the JDK that counts its gets. */
    private static final class CountingMap extends ConcurrentHashMap<Object, Object> {
        private static final long serialVersionUID = 1L;
        final transient java.util.concurrent.atomic.AtomicInteger gets = new java.util.concurrent.atomic.AtomicInteger();

        @Override
        public Object get(Object key) {
            gets.incrementAndGet();
            return super.get(key);
        }

        @Override
        public boolean equals(Object o) {
            return super.equals(o);
        }

        @Override
        public int hashCode() {
            return super.hashCode();
        }
    }

    @Test
    @DisplayName("a conditional removal on a map outside the JDK makes no extra get (#1955)")
    void aMapOutsideTheJdkGetsNoExtraRead() {
        AsyncTestContext context = newContext();
        AsyncTestContext.install(context);
        try {
            Map<Object, Object> followed = new ConcurrentHashMap<>();
            followed.put("seen", ConcurrentHashMap.newKeySet());
            AgentCollectionHooks.mapGet(followed, "seen"); // the detector follows a collection now
            CountingMap rooms = new CountingMap();
            rooms.put("lobby", ConcurrentHashMap.newKeySet());
            assertTrue(AgentCollectionHooks.mapRemove(rooms, "lobby", Collections.emptySet()));
            assertEquals(0, rooms.gets.get(), "the removal alone, as the code made it");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    /**
     * A walker takes a view of {@code map} and clears it after {@code other} ran on a second thread and
     * {@code before} on its own, the order an entry is thrown away unseen by (#2013).
     */
    private static NonAtomicConcurrentMapUpdateDetector.Report clearAfterAWalk(
            Map<Object, Object> map, Consumer<Map<Object, Object>> walk, Runnable other, Runnable before)
            throws InterruptedException {
        AsyncTestContext context = newContext();
        java.util.concurrent.atomic.AtomicInteger roles = new java.util.concurrent.atomic.AtomicInteger();
        together(context, meet -> {
            boolean walks = roles.getAndIncrement() == 0;
            if (walks) {
                walk.accept(map);
            }
            meet.run();
            if (!walks) {
                other.run();
            }
            meet.run();
            if (walks) {
                before.run();
                AgentCollectionHooks.mapClear(map);
            }
        });
        return reportOf(context);
    }

    private static boolean clearedAfterAWalk(NonAtomicConcurrentMapUpdateDetector.Report report) {
        return report.violations.stream().anyMatch(v -> v.startsWith("Cleared after a walk"));
    }

    private static Map<Object, Object> open() {
        Map<Object, Object> open = new ConcurrentHashMap<>();
        open.put("first", "open");
        return open;
    }

    private static final Consumer<Map<Object, Object>> VALUES = map -> AgentCollectionHooks.mapValues(map).forEach(v -> { });

    /** A copy as the agent weaves it, the call to {@code copied} aside. */
    private static Map<Object, Object> copyOf(Map<Object, Object> map) {
        AgentCopyHooks.copying(map);
        return new HashMap<>(map);
    }

    @Test
    @DisplayName("an entry put in between a walk and the walker's clear is reported, however either is made (#2013)")
    void anEntryClearedUnseenIsReported() throws InterruptedException {
        List<Consumer<Map<Object, Object>>> walks = List.of(VALUES,
                map -> AgentCollectionHooks.mapEntrySet(map).forEach(e -> { }),
                map -> AgentCollectionHooks.mapKeySet(map).forEach(k -> { }),
                map -> AgentCollectionHooks.mapForEach(map, (k, v) -> { }),
                map -> AgentCopyHooks.copied(map, copyOf(map)),
                map -> AgentCollectionHooks.mapPutAll(new HashMap<>(), map));
        List<Consumer<Map<Object, Object>>> puts = List.of(
                map -> AgentCollectionHooks.mapPut(map, "late", "open"),
                map -> AgentCollectionHooks.mapPutIfAbsent(map, "late", "open"),
                map -> AgentCollectionHooks.mapComputeIfAbsent(map, "late", k -> "open"),
                map -> AgentCollectionHooks.mapCompute(map, "late", (k, held) -> "open"),
                map -> AgentCollectionHooks.mapMerge(map, "late", "open", (held, more) -> more),
                map -> AgentCollectionHooks.mapPutAll(map, Map.of("late", "open", "first", "again")));
        for (Consumer<Map<Object, Object>> walk : walks) {
            for (Consumer<Map<Object, Object>> put : puts) {
                Map<Object, Object> open = open();
                NonAtomicConcurrentMapUpdateDetector.Report report =
                        clearAfterAWalk(open, walk, () -> put.accept(open), () -> { });
                String found = report.violations.stream().filter(v -> v.startsWith("Cleared after a walk"))
                        .findFirst().orElse("");
                assertTrue(found.contains("'late'") && !found.contains("'first'"),
                        "walk " + walks.indexOf(walk) + ", put " + puts.indexOf(put) + ": " + report);
                assertEquals(TrustTier.PROMPT, report.grades().get(report.violations.indexOf(found)).tier(),
                        "the order was seen; what the walk is for was not");
            }
        }
    }

    @Test
    @DisplayName("one place that clears a new map each time is one finding (#2013)")
    void onePlaceIsOneFinding() throws InterruptedException {
        AsyncTestContext context = newContext();
        java.util.concurrent.atomic.AtomicInteger roles = new java.util.concurrent.atomic.AtomicInteger();
        List<Map<Object, Object>> maps = List.of(open(), open(), open());
        together(context, meet -> {
            boolean walks = roles.getAndIncrement() == 0;
            for (Map<Object, Object> map : maps) {
                if (walks) {
                    VALUES.accept(map);
                }
                meet.run();
                if (!walks) {
                    AgentCollectionHooks.mapPut(map, "late", "open");
                }
                meet.run();
                if (walks) {
                    AgentCollectionHooks.mapClear(map);
                }
            }
        });
        List<String> found = reportOf(context).violations.stream()
                .filter(v -> v.startsWith("Cleared after a walk")).toList();
        assertEquals(1, found.size(), found.toString());
        assertTrue(found.get(0).contains("3 time(s)") && found.get(0).contains("AgentMapCheckThenActHooksTest"),
                found.get(0));
    }

    /** A map that lets another store in just after an update of a key it does not hold. */
    private static final class LateMap extends ConcurrentHashMap<Object, Object> {
        private static final long serialVersionUID = 1L;

        @Override
        public Object computeIfPresent(Object key, BiFunction<? super Object, ? super Object, ?> remapping) {
            Object current = super.computeIfPresent(key, remapping);
            AgentCollectionHooks.mapPut(this, "late", "open");
            return current;
        }

        @Override
        public Object compute(Object key, BiFunction<? super Object, ? super Object, ?> remapping) {
            Object current = super.compute(key, remapping);
            AgentCollectionHooks.mapPut(this, "late", "open");
            return current;
        }
    }

    @Test
    @DisplayName("an update that found nothing to remove does not hide an entry put in after it (#2013)")
    void anUpdateThatRemovedNothingHidesNoLateEntry() throws InterruptedException {
        for (Consumer<Map<Object, Object>> update : List.<Consumer<Map<Object, Object>>>of(
                map -> AgentCollectionHooks.mapComputeIfPresent(map, "late", (k, held) -> null),
                map -> AgentCollectionHooks.mapCompute(map, "late", (k, held) -> null))) {
            Map<Object, Object> open = new LateMap();
            assertTrue(clearedAfterAWalk(clearAfterAWalk(open, VALUES, () -> update.accept(open), () -> { })));
        }
    }

    @Test
    @DisplayName("a clear that took nothing unseen is silent (#2013)")
    void aClearThatLostNothingIsSilent() throws InterruptedException {
        Map<Object, Object> replaced = open();
        assertFalse(clearedAfterAWalk(clearAfterAWalk(replaced, VALUES,
                () -> AgentCollectionHooks.mapPut(replaced, "first", "again"), () -> { })), "no new entry");
        Map<Object, Object> refused = open();
        assertFalse(clearedAfterAWalk(clearAfterAWalk(refused, VALUES, () -> {
            AgentCollectionHooks.mapPutIfAbsent(refused, "first", "again");
            AgentCollectionHooks.mapComputeIfAbsent(refused, "first", k -> "again");
            AgentCollectionHooks.mapCompute(refused, "first", (k, held) -> "again");
            AgentCollectionHooks.mapCompute(refused, "late", (k, held) -> null);
            AgentCollectionHooks.mapMerge(refused, "first", "again", (held, more) -> more);
            AgentCollectionHooks.mapPutAll(refused, Map.of("first", "again"));
        }, () -> { })), "nor here");
        Map<Object, Object> unasked = Collections.synchronizedMap(open()); // the clear cannot ask it either
        assertFalse(clearedAfterAWalk(clearAfterAWalk(unasked, VALUES, () -> {
            AgentCollectionHooks.mapCompute(unasked, "first", (k, held) -> "again");
            AgentCollectionHooks.mapCompute(unasked, "late", (k, held) -> null);
            AgentCollectionHooks.mapMerge(unasked, "first", "again", (held, more) -> more);
            AgentCollectionHooks.mapPutAll(unasked, Map.of("first", "again"));
        }, () -> { })), "nor on a wrapper, where the hook alone decides");
        for (Consumer<Map<Object, Object>> takes : List.<Consumer<Map<Object, Object>>>of(
                map -> AgentCollectionHooks.mapRemove(map, "late"),
                map -> AgentCollectionHooks.mapRemove(map, "late", "open"),
                map -> AgentCollectionHooks.mapCompute(map, "late", (k, held) -> null),
                map -> AgentCollectionHooks.mapComputeIfPresent(map, "late", (k, held) -> null),
                map -> AgentCollectionHooks.mapMerge(map, "late", "open", (held, more) -> null))) {
            Map<Object, Object> taken = Collections.synchronizedMap(open()); // asked nothing at the clear
            assertFalse(clearedAfterAWalk(clearAfterAWalk(taken, VALUES, () -> {
                AgentCollectionHooks.mapPut(taken, "late", "open");
                takes.accept(taken);
            }, () -> { })), "taken out again by its owner");
        }
        Map<Object, Object> drained = open();
        assertFalse(clearedAfterAWalk(clearAfterAWalk(drained, VALUES,
                () -> AgentCollectionHooks.mapPut(drained, "late", "open"),
                () -> drained.entrySet().removeIf(e -> true))), "taken out where no hook sees the key");
        Map<Object, Object> early = open();
        assertFalse(clearedAfterAWalk(clearAfterAWalk(early, map -> { },
                () -> AgentCollectionHooks.mapPut(early, "late", "open"),
                () -> VALUES.accept(early))), "the walk came after the entry");
        Map<Object, Object> cache = open();
        assertFalse(clearedAfterAWalk(clearAfterAWalk(cache, map -> { },
                () -> AgentCollectionHooks.mapPut(cache, "late", "open"), () -> { })), "an invalidation walks nothing");
    }

    @Test
    @DisplayName("a view taken before the lock and walked under it with the clear is silent (#2013)")
    void aWalkAndClearUnderTheLockIsSilent() throws InterruptedException {
        Map<Object, Object> map = Collections.synchronizedMap(open());
        AsyncTestContext context = newContext();
        java.util.concurrent.atomic.AtomicInteger roles = new java.util.concurrent.atomic.AtomicInteger();
        together(context, meet -> {
            boolean walks = roles.getAndIncrement() == 0;
            Iterable<Object> view = walks ? iterable(AgentCollectionHooks.mapValues(map)) : List.of();
            meet.run();
            if (!walks) {
                AgentCollectionHooks.mapPut(map, "late", "open");
            }
            meet.run();
            if (walks) {
                synchronized (map) {
                    AgentCollectionHooks.iterableIterator(view).forEachRemaining(v -> { });
                    AgentCollectionHooks.mapClear(map);
                }
            }
        });
        assertFalse(clearedAfterAWalk(reportOf(context)), "the walk under the lock saw the late entry");
    }

    @Test
    @DisplayName("nor is a view copied under the lock, as a batch is taken out of a map (#2013)")
    void aCopyAndClearUnderTheLockIsSilent() throws InterruptedException {
        Map<Object, Object> map = Collections.synchronizedMap(open());
        AsyncTestContext context = newContext();
        java.util.concurrent.atomic.AtomicInteger roles = new java.util.concurrent.atomic.AtomicInteger();
        together(context, meet -> {
            boolean walks = roles.getAndIncrement() == 0;
            Collection<Object> view = walks ? AgentCollectionHooks.mapValues(map) : List.of();
            meet.run();
            if (!walks) {
                AgentCollectionHooks.mapPut(map, "late", "open");
            }
            meet.run();
            if (walks) {
                synchronized (map) {
                    AgentCopyHooks.copying(view);
                    AgentCopyHooks.copied(view, new ArrayList<>(view));
                    AgentCollectionHooks.mapClear(map);
                }
            }
        });
        assertFalse(clearedAfterAWalk(reportOf(context)), "the copy under the lock holds the late entry");
    }

    private static Iterable<Object> iterable(java.util.Collection<Object> view) {
        return view;
    }

    /** A key whose hash collides with every other's, and whose {@code equals} fails once {@code armed}. */
    private static final class Fragile {
        static final java.util.concurrent.atomic.AtomicBoolean ARMED = new java.util.concurrent.atomic.AtomicBoolean();

        @Override
        public int hashCode() {
            return 1;
        }

        @Override
        public boolean equals(Object o) {
            if (ARMED.get()) {
                throw new IllegalStateException("a clear never asks");
            }
            return this == o;
        }
    }

    @Test
    @DisplayName("a clear asks no key anything that can reach the caller (#2013)")
    void aThrowingEqualsDoesNotStopTheClear() throws InterruptedException {
        Map<Object, Object> map = new ConcurrentHashMap<>();
        Fragile late = new Fragile();
        clearAfterAWalk(map, VALUES, () -> {
            AgentCollectionHooks.mapPut(map, late, "open");
            AgentCollectionHooks.mapPut(map, new Fragile(), "open");
            map.remove(late); // where no hook sees it, so the clear is asked about a key it must compare
        }, () -> Fragile.ARMED.set(true));
        Fragile.ARMED.set(false);
        assertTrue(map.isEmpty(), "the clear ran");
    }

    @Test
    @DisplayName("a walker that used the map for something else before its clear is silent (#2013)")
    void aWalkThatIsOverIsSilent() throws InterruptedException {
        List<Consumer<Map<Object, Object>>> uses = List.of(
                map -> AgentCollectionHooks.mapGet(map, "absent"),
                AgentCollectionHooks::mapSize,
                map -> AgentCollectionHooks.mapPut(map, "mine", "open"));
        for (Consumer<Map<Object, Object>> use : uses) {
            Map<Object, Object> map = open();
            assertFalse(clearedAfterAWalk(clearAfterAWalk(map, VALUES,
                    () -> AgentCollectionHooks.mapPut(map, "late", "open"), () -> use.accept(map))),
                    "use " + uses.indexOf(use));
        }
        Map<Object, Object> removing = open();
        assertTrue(clearedAfterAWalk(clearAfterAWalk(removing, VALUES,
                () -> AgentCollectionHooks.mapPut(removing, "late", "open"),
                () -> AgentCollectionHooks.mapRemove(removing, "first"))), "a removal is the walk's own work");
    }

    @Test
    @DisplayName("a walk over the keys that gets each value is a walk, and an entry it got is not unseen (#2013)")
    void aWalkThatGetsEachValueIsAWalk() throws InterruptedException {
        Map<Object, Object> open = open();
        Consumer<Map<Object, Object>> gets = map ->
                AgentCollectionHooks.mapKeySet(map).forEach(k -> AgentCollectionHooks.mapGet(map, k));
        assertTrue(clearedAfterAWalk(clearAfterAWalk(open, gets,
                () -> AgentCollectionHooks.mapPut(open, "late", "open"),
                () -> AgentCollectionHooks.mapGet(open, "first"))), "the loop's own get ended its walk");
        Map<Object, Object> seen = open();
        assertFalse(clearedAfterAWalk(clearAfterAWalk(seen, gets,
                () -> AgentCollectionHooks.mapPut(seen, "late", "open"),
                () -> AgentCollectionHooks.mapGet(seen, "late"))), "the walk reached the late entry");
    }

    @Test
    @DisplayName("a view asked for one element, and the view of a WeakHashMap, are no walks (#2013)")
    void whatIsNoWalkIsSilent() throws InterruptedException {
        Map<Object, Object> asked = open();
        assertFalse(clearedAfterAWalk(clearAfterAWalk(asked,
                map -> AgentCollectionHooks.collectionContains(AgentCollectionHooks.mapKeySet(map), "first"),
                () -> AgentCollectionHooks.mapPut(asked, "late", "open"), () -> { })), "a lookup through the view");
        Map<Object, Object> weakKeys = new java.util.WeakHashMap<>(open());
        assertFalse(clearedAfterAWalk(clearAfterAWalk(weakKeys, VALUES,
                () -> AgentCollectionHooks.mapPut(weakKeys, "late", "open"), () -> { })), "its keys would be kept alive");
    }

    @Test
    @DisplayName("an entry taken out where no hook names its key is no loss, whichever JDK map held it (#2013)")
    void anEntryTakenThroughAViewOrAPollIsSilent() throws InterruptedException {
        for (Map<Object, Object> map : List.<Map<Object, Object>>of(new HashMap<>(open()),
                new java.util.LinkedHashMap<>(open()), new java.util.concurrent.ConcurrentSkipListMap<>(open()))) {
            assertTrue(clearedAfterAWalk(clearAfterAWalk(map, VALUES,
                    () -> AgentCollectionHooks.mapPut(map, "late", "open"), () -> { })), "left in " + map.getClass());
            map.put("first", "open");
            assertFalse(clearedAfterAWalk(clearAfterAWalk(map, VALUES,
                    () -> AgentCollectionHooks.mapPut(map, "late", "open"),
                    () -> map.keySet().remove("late"))), "taken from " + map.getClass());
        }
    }

    @Test
    @DisplayName("an entry another thread's clear had taken already is no loss of the walker's (#2013)")
    void anEntryAnotherClearTookIsSilent() throws InterruptedException {
        Map<Object, Object> map = new HashMap<>(open()); // no question to a map that is not a ConcurrentHashMap
        assertFalse(clearedAfterAWalk(clearAfterAWalk(map, VALUES, () -> {
            AgentCollectionHooks.mapPut(map, "late", "open");
            AgentCollectionHooks.mapClear(map);
        }, () -> { })));
    }
}
