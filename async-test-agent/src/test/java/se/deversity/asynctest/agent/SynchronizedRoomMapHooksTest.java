package se.deversity.asynctest.agent;

import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AgentCollectionHooks;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.diagnostics.NonAtomicConcurrentMapUpdateDetector;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A member lost when another thread unlinks the live set holding it (#1955), on a
 * {@code Collections.synchronizedMap} wrapper (#2103). The detector reads the entry before the
 * conditional removal, under the wrapper's monitor, so it follows a wrapper only over a JDK map
 * whose {@code get} changes nothing. It can tell that only by reading the wrapper's backing map,
 * a private field in {@code java.util}, which the agent opens to the library: this runs attached.
 */
@Tag("e2e")
class SynchronizedRoomMapHooksTest {

    private static final String LOST = "1 member(s) lost unless rechecked ('j' added by thread 'joiner'";

    @BeforeAll
    static void attachWithCollectionWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,collections=true");
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "the other thread never arrived");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** A set whose equals, once it finds an equal, runs {@code gate}; the compare a removal makes. */
    private static final class GatedSet extends CopyOnWriteArraySet<Object> {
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
     * The joiner reads the room, the remover's {@code remove(room, empty)} compares the set as
     * empty, and inside that removal the joiner adds and never reads the room again (#2101). A
     * read-back would wait for the wrapper's monitor and find the room gone.
     */
    private static NonAtomicConcurrentMapUpdateDetector.Report lostJoin(Map<Object, Object> rooms)
            throws InterruptedException {
        AsyncTestContext context = new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        CountDownLatch read = new CountDownLatch(1);
        CountDownLatch compared = new CountDownLatch(1);
        CountDownLatch joined = new CountDownLatch(1);
        AtomicBoolean gated = new AtomicBoolean();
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
                Collection<Object> set = (Collection<Object>) AgentCollectionHooks.mapGet(rooms, "lobby");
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
        assertNull(failure.get(), () -> "a side failed: " + failure.get());
        AsyncTestContext.install(context);
        try {
            return AsyncTestContext.nonAtomicConcurrentMapUpdateDetector().analyze();
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a join lost through a synchronizedMap over a HashMap is reported")
    void aJoinLostThroughASynchronizedHashMapIsReported() throws InterruptedException {
        var report = lostJoin(Collections.synchronizedMap(new HashMap<>()));
        assertTrue(report.toString().contains(LOST), report::toString);
    }

    @Test
    @DisplayName("a join lost through a synchronizedSortedMap over a TreeMap is reported")
    void aJoinLostThroughASynchronizedTreeMapIsReported() throws InterruptedException {
        var report = lostJoin(Collections.synchronizedSortedMap(new TreeMap<>()));
        assertTrue(report.toString().contains(LOST), report::toString);
    }

    @Test
    @DisplayName("a join lost through a synchronizedMap over an insertion-ordered LinkedHashMap is reported (#2103)")
    void aJoinLostThroughASynchronizedInsertionOrderedMapIsReported() throws InterruptedException {
        assertTrue(NonAtomicConcurrentMapUpdateDetector.followsValuesOf(Collections.synchronizedMap(new LinkedHashMap<>())),
                "a get on an insertion-ordered LinkedHashMap only reads");
        var report = lostJoin(Collections.synchronizedMap(new LinkedHashMap<>()));
        assertTrue(report.toString().contains(LOST), report::toString);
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
    @DisplayName("the read before a conditional removal through the wrapper is made under its mutex (#2103 review)")
    void theReadBeforeARemovalHoldsTheWrappersMutex() {
        AsyncTestContext context = new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        AsyncTestContext.install(context);
        try {
            Map<Object, Object> followed = new ConcurrentHashMap<>();
            followed.put("seen", ConcurrentHashMap.newKeySet());
            AgentCollectionHooks.mapGet(followed, "seen"); // the detector follows a collection now
            Map<Object, Object> rooms = Collections.synchronizedMap(new HashMap<>());
            assertSame(rooms, NonAtomicConcurrentMapUpdateDetector.removalMonitorOf(rooms),
                    "a plain synchronizedMap locks on itself");
            ProbingKey key = new ProbingKey(rooms);
            rooms.put(key, ConcurrentHashMap.newKeySet());
            assertTrue(AgentCollectionHooks.mapRemove(rooms, key, Collections.emptySet()));
            assertTrue(key.heldByTheHook, "the hook holds the wrapper's mutex across its read and the removal");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a wrapper over a map whose keys equals does not tell apart is not followed (#2103 review)")
    void aWrapperOverAMapOfOtherKeyIdentityIsNotFollowed() {
        assertTrue(NonAtomicConcurrentMapUpdateDetector.followsValuesOf(Collections.synchronizedMap(new TreeMap<>())));
        assertFalse(NonAtomicConcurrentMapUpdateDetector.followsValuesOf(
                Collections.synchronizedMap(new TreeMap<>(String.CASE_INSENSITIVE_ORDER))));
        assertFalse(NonAtomicConcurrentMapUpdateDetector.followsValuesOf(
                Collections.synchronizedMap(new java.util.IdentityHashMap<>())));
    }

    /**
     * A map class of the user's that counts its gets; in access order each moves the entry to the
     * end. In insertion order it is rejected by its class alone, as a subclass's get may do anything.
     */
    private static final class CountingMap extends LinkedHashMap<Object, Object> {
        private static final long serialVersionUID = 1L;
        final transient AtomicInteger gets = new AtomicInteger();

        CountingMap(boolean accessOrder) {
            super(16, 0.75f, accessOrder);
        }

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
    @DisplayName("a wrapper over a map whose get has effects is not read before the removal")
    void aWrapperOverAMapWhoseGetHasEffectsGetsNoExtraRead() {
        AsyncTestContext context = new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        AsyncTestContext.install(context);
        try {
            Map<Object, Object> followed = new ConcurrentHashMap<>();
            followed.put("seen", ConcurrentHashMap.newKeySet());
            AgentCollectionHooks.mapGet(followed, "seen"); // the detector follows a collection now
            for (Map<Object, Object> backing : java.util.List.<Map<Object, Object>>of(
                    new LinkedHashMap<>(16, 0.75f, true), new CountingMap(true), new CountingMap(false))) {
                backing.put("lobby", ConcurrentHashMap.newKeySet());
                backing.put("other", ConcurrentHashMap.newKeySet());
                Map<Object, Object> rooms = Collections.synchronizedMap(backing);
                // A compare that fails removes nothing, so a get before it would show as a reorder.
                assertFalse(AgentCollectionHooks.mapRemove(rooms, "lobby", java.util.Set.of("x")));
                assertEquals(java.util.List.of("lobby", "other"), new java.util.ArrayList<>(backing.keySet()),
                        "no read reordered the access-ordered map");
                if (backing instanceof CountingMap counting) {
                    assertEquals(0, counting.gets.get(), "a map class of the user's is never read first");
                    assertFalse(NonAtomicConcurrentMapUpdateDetector.followsValuesOf(rooms));
                }
            }
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("an access-ordered map under the wrapper is not followed, so its join is not judged")
    void anAccessOrderedMapUnderTheWrapperIsNotFollowed() throws InterruptedException {
        var report = lostJoin(Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true)));
        assertFalse(report.toString().contains("member(s) lost"), report::toString);
    }
}
