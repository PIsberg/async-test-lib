package se.deversity.asynctest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.SynchronizedCollectionIterationDetector;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Iterating a {@code Collections.synchronized*} wrapper without its lock, reported through the
 * woven hooks alone.
 *
 * <p>The wrappers' javadoc requires the caller to hold the wrapper's monitor while iterating, and a
 * map's views iterate under the map's monitor. {@code SYNCHRONIZED_COLLECTION_ITERATION} heard only
 * what a body recorded about itself. The agent now substitutes {@code iterator()},
 * {@code stream()} and the map views, and the hook asks {@code Thread.holdsLock} of the monitor the
 * wrapper actually uses.
 */
class AgentSynchronizedIterationHooksTest {

    private static AsyncTestContext context;

    private static void installed() {
        context = new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        AsyncTestContext.install(context);
    }

    /**
     * Runs {@code call} on another thread inside the same run, so the wrapper is not confined to
     * the test's thread: a lock-free iteration is reported only then (#1608).
     */
    private static void onAnotherThread(Runnable call) {
        AsyncTestContext run = context;
        Thread other = new Thread(() -> {
            AsyncTestContext.install(run);
            try {
                call.run();
            } finally {
                AsyncTestContext.uninstall();
            }
        });
        other.start();
        try {
            other.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static SynchronizedCollectionIterationDetector.SynchronizedCollectionIterationReport report() {
        return AsyncTestContext.synchronizedCollectionIterationDetector().analyze();
    }

    @Test
    @DisplayName("iterating a synchronizedList without its lock is reported")
    void unguardedListIterationIsReported() {
        installed();
        try {
            List<Object> list = Collections.synchronizedList(new ArrayList<>(List.of("a", "b")));
            Iterator<Object> it = AgentCollectionHooks.iterableIterator(list);
            assertTrue(it.hasNext(), "the hook returns the wrapper's own iterator");
            onAnotherThread(() -> AgentCollectionHooks.collectionAdd(list, "c"));

            assertTrue(report().hasIssues(),
                    "the list's javadoc requires synchronized (list) around iteration: " + report());
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("the same iteration inside synchronized (list) stays silent")
    void guardedListIterationIsSilent() {
        installed();
        try {
            List<Object> list = Collections.synchronizedList(new ArrayList<>(List.of("a")));
            synchronized (list) {
                AgentCollectionHooks.iterableIterator(list).next();
                AgentCollectionHooks.collectionStream(list).count();
            }
            assertFalse(report().hasIssues(), "the documented way: " + report());
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("streaming a synchronizedList without its lock is reported")
    void unguardedListStreamIsReported() {
        installed();
        try {
            List<Object> list = Collections.synchronizedList(new ArrayList<>(List.of("a", "b")));
            assertEquals(2, AgentCollectionHooks.collectionStream(list).count());
            onAnotherThread(() -> AgentCollectionHooks.collectionAdd(list, "c"));

            assertTrue(report().hasIssues(),
                    "a stream walks the backing list unguarded exactly as an iterator does");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("iterating a synchronizedMap's entrySet without the map's lock is reported")
    void unguardedMapViewIterationIsReported() {
        installed();
        try {
            Map<Object, Object> map = Collections.synchronizedMap(new HashMap<>(Map.of("k", "v")));
            @SuppressWarnings("unchecked")
            Iterable<Object> entries = (Iterable<Object>) (Iterable<?>) AgentCollectionHooks.mapEntrySet(map);
            AgentCollectionHooks.iterableIterator(entries).next();
            onAnotherThread(() -> AgentCollectionHooks.mapPut(map, "k2", "v2"));

            assertTrue(report().hasIssues(),
                    "a view iterates under the map's monitor, which was not held: " + report());
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("iterating a map view inside synchronized (map) stays silent")
    void guardedMapViewIterationIsSilent() {
        installed();
        try {
            Map<Object, Object> map = Collections.synchronizedMap(new HashMap<>(Map.of("k", "v")));
            synchronized (map) {
                AgentCollectionHooks.iterableIterator(AgentCollectionHooks.mapKeySet(map)).next();
                Collection<Object> values = AgentCollectionHooks.mapValues(map);
                AgentCollectionHooks.iterableIterator(values).next();
            }
            assertFalse(report().hasIssues(),
                    "holding the map's monitor guards its views; asking the view's own monitor "
                            + "would report the documented idiom: " + report());
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("plain collections and synchronized sets of unknown origin are not judged")
    void notJudged() {
        installed();
        try {
            AgentCollectionHooks.iterableIterator(new ArrayList<>(List.of("a"))).next();
            Set<Object> set = Collections.synchronizedSet(new HashSet<>(Set.of("a")));
            AgentCollectionHooks.iterableIterator(set).next();

            assertFalse(report().hasIssues(),
                    "a plain list is not a wrapper, and a synchronized set the run did not see "
                            + "come out of a map could be a view guarded by a map's monitor, so "
                            + "judging it against its own would report correct code: " + report());
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("#1608: a synchronizedList only this thread used is not reported when iterated without its lock")
    void confinedListIterationIsSilent() {
        installed();
        try {
            List<Object> mine = Collections.synchronizedList(new ArrayList<>());
            AgentCollectionHooks.collectionAdd(mine, "a");
            AgentCollectionHooks.iterableIterator(mine).next();
            assertFalse(report().hasIssues(), "nothing else could have modified it: " + report());
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("#1608: a synchronizedMap view only this thread used is not reported when iterated without the map's lock")
    void confinedMapViewIterationIsSilent() {
        installed();
        try {
            Map<Object, Object> mine = Collections.synchronizedMap(new HashMap<>());
            AgentCollectionHooks.mapPut(mine, "k", "v");
            @SuppressWarnings("unchecked")
            Iterable<Object> entries = (Iterable<Object>) (Iterable<?>) AgentCollectionHooks.mapEntrySet(mine);
            AgentCollectionHooks.iterableIterator(entries).next();
            assertFalse(report().hasIssues(), "the map never left this thread: " + report());
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("#1608: another thread writing the map a view iterates without its lock is reported")
    void anotherThreadWritingTheViewsMapIsReported() {
        installed();
        try {
            Map<Object, Object> shared = Collections.synchronizedMap(new HashMap<>(Map.of("k", "v")));
            @SuppressWarnings("unchecked")
            Iterable<Object> keys = (Iterable<Object>) (Iterable<?>) AgentCollectionHooks.mapKeySet(shared);
            AgentCollectionHooks.iterableIterator(keys).next();
            onAnotherThread(() -> AgentCollectionHooks.mapPut(shared, "k2", "v2"));
            assertTrue(report().hasIssues(), "the map's writer makes the view's iteration a race: " + report());
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("#1632: a writer that used the map only before the view was first walked still counts")
    void aWriterSeenOnlyBeforeTheFirstIterationCounts() {
        installed();
        try {
            Map<Object, Object> shared = Collections.synchronizedMap(new HashMap<>(Map.of("k", "v")));
            onAnotherThread(() -> AgentCollectionHooks.mapPut(shared, "k2", "v2"));
            @SuppressWarnings("unchecked")
            Iterable<Object> keys = (Iterable<Object>) (Iterable<?>) AgentCollectionHooks.mapKeySet(shared);
            AgentCollectionHooks.iterableIterator(keys).next();
            assertTrue(report().hasIssues(),
                    "the other thread wrote the map before this one walked its view without the lock: " + report());
        } finally {
            AsyncTestContext.uninstall();
        }
    }
}
