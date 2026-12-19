package se.deversity.asynctest;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.CompletableFutureCompletionLeakDetector;
import se.deversity.asynctest.report.Violation;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code new CompletableFuture<>()} in woven code is handed to
 * {@code CompletableFutureCompletionLeakDetector} as it is built, so one left pending on an
 * exception path is reported with no record call (#1054).
 *
 * <p>The detector already learns of a completion from the future itself, through a
 * {@code whenComplete} callback; what the recording API needed the test for was the creation. The
 * bodies make the call the agent inserts after the constructor by hand,
 * {@code AgentConstructionHooks.completableFutureConstructed}.
 */
class PendingFutureAgentFeedTest {

    private static List<Violation> leakFindings(boolean completeOnFailure) throws Throwable {
        try (AsyncFindings findings = AsyncFindings.collect()) {
            AsyncTestRunner.run(AsyncTestConfig.builder().threads(2).invocations(3)
                    .includes(new DetectorType[] {DetectorType.COMPLETABLE_FUTURE_COMPLETION_LEAKS})
                    .timeoutMs(60_000).licenseMockMode(true).build(), () -> {
                CompletableFuture<String> future = new CompletableFuture<>();
                AgentConstructionHooks.completableFutureConstructed(future);
                try {
                    throw new IllegalStateException("backend down");
                } catch (IllegalStateException e) {
                    if (completeOnFailure) {
                        future.completeExceptionally(e);
                    }
                    // otherwise the bug: nobody waiting on the future will ever hear back
                }
                waitBriefly(future);
            });
            return findings.violationsFrom("CompletableFutureCompletionLeak");
        }
    }

    /** The woven form of {@code future.get(1, MILLISECONDS)} in a caller that gives up. */
    @SuppressWarnings("unchecked")
    private static void waitBriefly(CompletableFuture<?> future) {
        try {
            AgentConcurrencyUtilHooks.get((Future<Object>) (Future<?>) future, 1, TimeUnit.MILLISECONDS);
        } catch (TimeoutException | ExecutionException expected) {
            // it never hears back, or hears of the failure
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** What a run reports when each body builds one woven future and does {@code use} with it. */
    private static List<Violation> findingsWhen(Consumer<CompletableFuture<Object>> use) throws Throwable {
        try (AsyncFindings findings = AsyncFindings.collect()) {
            AsyncTestRunner.run(AsyncTestConfig.builder().threads(2).invocations(3)
                    .includes(new DetectorType[] {DetectorType.COMPLETABLE_FUTURE_COMPLETION_LEAKS})
                    .timeoutMs(60_000).licenseMockMode(true).build(), () -> {
                CompletableFuture<Object> future = new CompletableFuture<>();
                AgentConstructionHooks.completableFutureConstructed(future);
                use.accept(future);
            });
            return findings.violationsFrom("CompletableFutureCompletionLeak");
        }
    }

    /** One finding, which says how many futures it is about. */
    private static void assertCounts(int futures, List<Violation> found, String why) {
        assertEquals(1, found.size(), why + ": " + found);
        assertTrue(found.get(0).message().contains(futures + " uncompleted CompletableFuture(s)"),
                why + ": " + found);
    }

    @Test
    void aPendingFutureNothingEverWaitsOnIsNotReported() throws Throwable {
        List<Violation> found = findingsWhen(future -> { });
        assertTrue(found.isEmpty(), "a future that lost a putIfAbsent race is garbage: nobody can be stuck on it"
                + " (#1735): " + found);
    }

    /** What a run reports when each body builds one woven future at {@code site} and does {@code use} with it. */
    private static List<Violation> findingsWhenBuiltIn(String site, Consumer<CompletableFuture<Object>> use)
            throws Throwable {
        try (AsyncFindings findings = AsyncFindings.collect()) {
            AsyncTestRunner.run(AsyncTestConfig.builder().threads(2).invocations(3)
                    .includes(new DetectorType[] {DetectorType.COMPLETABLE_FUTURE_COMPLETION_LEAKS})
                    .timeoutMs(60_000).licenseMockMode(true).build(), () -> {
                CompletableFuture<Object> future = new CompletableFuture<>();
                AgentConstructionHooks.completableFutureConstructedIn(future, site);
                use.accept(future);
            });
            return findings.violationsFrom("CompletableFutureCompletionLeak");
        }
    }

    @Test
    void aPendingFutureTheMethodThatBuiltItReturnedIsReported() throws Throwable {
        assertCounts(6, findingsWhenBuiltIn("Service.lookup()", future ->
                AgentConstructionHooks.completableFutureReturned(future, "Service.lookup()")),
                "the method handed its caller a future it never completed, and the test ignored it (#1741)");
    }

    @Test
    void aPendingFutureAnotherMethodReturnedIsNotReported() throws Throwable {
        List<Violation> found = findingsWhenBuiltIn("Request.<init>()", future ->
                AgentConstructionHooks.completableFutureReturned(future, "Request.replyFuture()"));
        assertTrue(found.isEmpty(), "a getter returning a future held in a field says nothing about it (#1741): "
                + found);
    }

    @Test
    void aReturnedFutureThatLosesPutIfAbsentIsNotReported() throws Throwable {
        Map<Object, Object> cache = new ConcurrentHashMap<>();
        cache.put("key", CompletableFuture.completedFuture("winner"));
        List<Violation> found = findingsWhenBuiltIn("Cache.newEntry()", future -> {
            AgentConstructionHooks.completableFutureReturned(future, "Cache.newEntry()");
            AgentCollectionHooks.mapPutIfAbsent(cache, "key", future);
        });
        assertTrue(found.isEmpty(), "the loser is dropped and nobody can be stuck on it (#1735, #1741): " + found);
    }

    @Test
    void aReturnedFutureThatIsCompletedIsNotReported() throws Throwable {
        List<Violation> found = findingsWhenBuiltIn("Service.lookup()", future -> {
            AgentConstructionHooks.completableFutureReturned(future, "Service.lookup()");
            future.complete("done");
        });
        assertTrue(found.isEmpty(), "" + found);
    }

    /** Gives every body its own key, so no store replaces another. */
    private static final java.util.concurrent.atomic.AtomicLong KEYS = new java.util.concurrent.atomic.AtomicLong();

    @Test
    void aPendingFutureLeftInAMapIsReported() throws Throwable {
        Map<Object, Object> pending = new ConcurrentHashMap<>();
        assertCounts(6, findingsWhen(future -> AgentCollectionHooks.mapPut(pending, KEYS.incrementAndGet(), future)),
                "a request whose reply never came: its future is still in the map, pending (#1803)");
    }

    @Test
    void aPendingFutureLeftInAMapByPutIfAbsentIsReported() throws Throwable {
        Map<Object, Object> pending = new ConcurrentHashMap<>();
        assertCounts(6, findingsWhen(future ->
                        AgentCollectionHooks.mapPutIfAbsent(pending, KEYS.incrementAndGet(), future)),
                "the winner of putIfAbsent went into the map and was never completed (#1803)");
    }

    @Test
    void aPendingFutureLeftInAMapByComputeIfAbsentIsReported() throws Throwable {
        Map<Object, Object> pending = new ConcurrentHashMap<>();
        assertCounts(6, findingsWhen(future ->
                        AgentCollectionHooks.mapComputeIfAbsent(pending, KEYS.incrementAndGet(), key -> future)),
                "computeIfAbsent stored the future and nothing completed it (#1803)");
    }

    @Test
    void aPendingFutureLeftInACollectionOrAQueueIsReported() throws Throwable {
        Collection<Object> waiters = Collections.synchronizedList(new ArrayList<>());
        assertCounts(6, findingsWhen(future -> AgentCollectionHooks.collectionAdd(waiters, future)),
                "a waiter whose turn never came is still in the list, pending (#1854)");
        Queue<Object> queue = new ConcurrentLinkedQueue<>();
        assertCounts(6, findingsWhen(future -> AgentCollectionHooks.queueOffer(queue, future)),
                "and in a queue (#1854)");
        BlockingQueue<Object> blocking = new LinkedBlockingQueue<>();
        assertCounts(6, findingsWhen(future -> AgentConcurrencyUtilHooks.offer(blocking, future)),
                "and in a blocking queue, whose hooks are another class's (#1854)");
    }

    @Test
    void everyPendingFutureOfABatchIsReported() throws Throwable {
        Collection<Object> waiters = Collections.synchronizedList(new ArrayList<>());
        assertCounts(6, findingsWhen(future ->
                        AgentCollectionHooks.collectionAddAll(waiters, List.of("not a future", future))),
                "addAll put it in the list behind another element, and its turn never came (#1854)");
        Queue<Object> queue = new ConcurrentLinkedQueue<>();
        assertCounts(6, findingsWhen(future -> AgentCollectionHooks.collectionAddAll(queue, List.of(future))),
                "and in a queue with an addAll of its own (#1854)");
        BlockingQueue<Object> blocking = new LinkedBlockingQueue<>();
        assertCounts(6, findingsWhen(future -> AgentCollectionHooks.collectionAddAll(blocking, List.of(future))),
                "and in one filled an element at a time (#1854)");
        Collection<Object> published = new java.util.concurrent.CopyOnWriteArrayList<>();
        assertCounts(6, findingsWhen(future -> AgentCollectionHooks.collectionAddAll(published, List.of(future))),
                "and in a list that publishes its elements (#1854)");
    }

    @Test
    void aPendingFutureSetInAListIsReported() throws Throwable {
        List<Object> slots = Collections.synchronizedList(new ArrayList<>(Collections.nCopies(6, "free")));
        java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger();
        assertCounts(6, findingsWhen(future -> AgentCollectionHooks.listSet(slots, next.getAndIncrement(), future)),
                "each slot still holds a future nothing completes (#1854)");
    }

    @Test
    void aPendingFutureReplacedInItsSlotIsNotReported() throws Throwable {
        List<Object> slots = Collections.synchronizedList(new ArrayList<>(Collections.nCopies(6, "free")));
        java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger();
        List<Violation> found = findingsWhen(future -> {
            int slot = next.getAndIncrement();
            AgentCollectionHooks.listSet(slots, slot, future);
            AgentCollectionHooks.listSet(slots, slot, "free");
        });
        assertTrue(found.isEmpty(), "the slot was given back: nobody can reach its future any more (#1854): " + found);
    }

    /** A source that is not the JDK's, and builds its elements each time it is walked, as a lazy view does. */
    private static final class LazySource extends java.util.AbstractCollection<Object> {
        private final java.util.concurrent.atomic.AtomicInteger walks = new java.util.concurrent.atomic.AtomicInteger();

        @Override
        public java.util.Iterator<Object> iterator() {
            walks.incrementAndGet();
            return List.<Object>of("built on demand").iterator();
        }

        @Override
        public int size() {
            return 1;
        }
    }

    @Test
    void aSourceOutsideTheJdkIsReadOnceWhateverItGoesInto() throws Throwable {
        Map<String, java.util.function.Supplier<Collection<Object>>> receivers = Map.of(
                "a plain list", ArrayList::new,
                "a synchronized list", () -> Collections.synchronizedList(new ArrayList<>()),
                "a list that publishes its elements", java.util.concurrent.CopyOnWriteArrayList::new,
                "a queue with an addAll of its own", ConcurrentLinkedQueue::new,
                "a queue filled an element at a time", LinkedBlockingQueue::new);
        for (Map.Entry<String, java.util.function.Supplier<Collection<Object>>> receiver : receivers.entrySet()) {
            LazySource source = new LazySource();
            findingsWhen(future -> {
                Collection<Object> into = receiver.getValue().get();
                AgentCollectionHooks.collectionAddAll(into, source);
                assertEquals(1, into.size(), receiver.getKey());
            });
            assertEquals(6, source.walks.get(), "once a body, as without the agent: a second read builds a"
                    + " second set of elements, into " + receiver.getKey());
        }
    }

    @Test
    void aMapOutsideTheJdkIsReadOnceByPutAll() {
        java.util.concurrent.atomic.AtomicInteger built = new java.util.concurrent.atomic.AtomicInteger();
        Map<Object, Object> view = new java.util.AbstractMap<>() {
            @Override
            public java.util.Set<Map.Entry<Object, Object>> entrySet() {
                return java.util.Set.of(Map.entry("key", "value " + built.incrementAndGet()));
            }
        };
        Map<Object, Object> into = new ConcurrentHashMap<>();
        AgentCollectionHooks.mapPutAll(into, view);
        assertEquals(Map.of("key", "value 1"), into, "the value stored is the one the hook released");
    }

    /** A source that cannot be read: the caller gets its exception, as without the agent. */
    @Test
    void anUnreadableSourceFailsTheAddAllItself() {
        Collection<Object> unreadable = new java.util.AbstractCollection<>() {
            @Override
            public java.util.Iterator<Object> iterator() {
                throw new IllegalStateException("closed");
            }

            @Override
            public int size() {
                return 1;
            }
        };
        List<Object> into = Collections.synchronizedList(new ArrayList<>());
        assertEquals("closed", org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> AgentCollectionHooks.collectionAddAll(into, unreadable)).getMessage());
        assertTrue(into.isEmpty());
    }

    @Test
    void anUnreadableSourceFailsTheAddAllWhileFuturesAreWatched() throws Throwable {
        // A JDK view, so the hook reads it for its futures, over a source that cannot be read.
        Collection<Object> view = Collections.unmodifiableCollection(new java.util.AbstractCollection<>() {
            @Override
            public java.util.Iterator<Object> iterator() {
                throw new IllegalStateException("closed");
            }

            @Override
            public int size() {
                return 1;
            }
        });
        List<Violation> found = findingsWhen(future -> assertEquals("closed",
                org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                        () -> AgentCollectionHooks.collectionAddAll(new ArrayList<>(), view)).getMessage()));
        assertTrue(found.isEmpty(), "nothing went in: " + found);
    }

    /** A list of the program's own, which keeps what it was handed. */
    private static final class AskingList extends ArrayList<Object> {
        private static final long serialVersionUID = 1L;
        private transient Collection<?> given;

        @Override
        public boolean addAll(Collection<?> elements) {
            given = elements;
            return super.addAll(elements);
        }
    }

    /** A map of the program's own, which keeps what it was handed. */
    private static final class AskingMap extends ConcurrentHashMap<Object, Object> {
        private static final long serialVersionUID = 1L;
        private transient Map<?, ?> given;

        @Override
        public void putAll(Map<?, ?> entries) {
            given = entries;
            super.putAll(entries);
        }
    }

    @Test
    void aReceiverOutsideTheJdkIsHandedTheCallersOwnSource() throws Throwable {
        LazySource source = new LazySource();
        Map<Object, Object> entries = new java.util.AbstractMap<>() {
            @Override
            public java.util.Set<Map.Entry<Object, Object>> entrySet() {
                return java.util.Set.of(Map.entry("key", "value"));
            }
        };
        findingsWhen(future -> {
            AskingList list = new AskingList();
            AgentCollectionHooks.collectionAddAll(list, source);
            org.junit.jupiter.api.Assertions.assertSame(source, list.given, "it may ask what the source is");
            AskingMap map = new AskingMap();
            AgentCollectionHooks.mapPutAll(map, entries);
            org.junit.jupiter.api.Assertions.assertSame(entries, map.given, "and so may a map");
            assertEquals(Map.of("key", "value"), map);
        });
    }

    /** A queue and a map of the program's own that leave {@code addAll} and {@code putAll} to the JDK. */
    private static final class InheritingQueue extends ConcurrentLinkedQueue<Object> {
        private static final long serialVersionUID = 1L;
    }

    private static final class InheritingMap extends ConcurrentHashMap<Object, Object> {
        private static final long serialVersionUID = 1L;
    }

    @Test
    void aReceiverThatInheritsTheJdksAddAllReadsItsSourceOnce() throws Throwable {
        LazySource source = new LazySource();
        findingsWhen(future -> AgentCollectionHooks.collectionAddAll(new InheritingQueue(), source));
        assertEquals(6, source.walks.get(), "its class is the program's, but the addAll that runs is the JDK's (#2225)");

        java.util.concurrent.atomic.AtomicInteger built = new java.util.concurrent.atomic.AtomicInteger();
        Map<Object, Object> into = new InheritingMap();
        AgentCollectionHooks.mapPutAll(into, new java.util.AbstractMap<>() {
            @Override
            public java.util.Set<Map.Entry<Object, Object>> entrySet() {
                return java.util.Set.of(Map.entry("key", "value " + built.incrementAndGet()));
            }
        });
        assertEquals(Map.of("key", "value 1"), into, "and so for a putAll (#2225)");
    }

    @Test
    void aJdkViewOfALazySourceIsReadOnce() throws Throwable {
        for (Collection<Object> into : List.of(new ConcurrentLinkedQueue<>(), new ArrayList<>())) {
            LazySource source = new LazySource();
            Collection<Object> view = Collections.unmodifiableCollection(source);
            findingsWhen(future -> {
                synchronized (into) {
                    AgentCollectionHooks.collectionAddAll(into, view);
                }
            });
            assertEquals(6, source.walks.get(), "the view is the JDK's, what it reads is not (#2225), into "
                    + into.getClass());
        }
    }

    @Test
    void aQueueAddedToItselfIsStillRefused() {
        Queue<Object> queue = new ConcurrentLinkedQueue<>(List.of("one"));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> AgentCollectionHooks.collectionAddAll(queue, queue), "a copy would hide that it is itself");
        assertEquals(1, queue.size());
    }

    @Test
    void aPendingFutureFromASourceOutsideTheJdkIsReported() throws Throwable {
        Collection<Object> waiters = Collections.synchronizedList(new ArrayList<>());
        assertCounts(6, findingsWhen(future -> AgentCollectionHooks.collectionAddAll(waiters,
                new java.util.AbstractCollection<Object>() {
                    @Override
                    public java.util.Iterator<Object> iterator() {
                        return List.<Object>of(future).iterator();
                    }

                    @Override
                    public int size() {
                        return 1;
                    }
                })), "a library's own list hands its futures over like a JDK one");
    }

    @Test
    void aPendingFutureTakenBackOutOfAQueueIsNotReported() throws Throwable {
        Queue<Object> queue = new ConcurrentLinkedQueue<>();
        List<Violation> found = findingsWhen(future -> {
            AgentCollectionHooks.queueOffer(queue, future);
            AgentCollectionHooks.collectionRemove(queue, future);
        });
        assertTrue(found.isEmpty(), "a waiter that gave up: nobody can reach its future any more (#1854): " + found);
    }

    @Test
    void aCompletedFutureLeftInAQueueIsNotReported() throws Throwable {
        Queue<Object> queue = new ConcurrentLinkedQueue<>();
        List<Violation> found = findingsWhen(future -> {
            AgentCollectionHooks.queueOffer(queue, future);
            future.complete("your turn");
        });
        assertTrue(found.isEmpty(), "" + found);
    }

    /** A queue that is not the JDK's: walking it after the run would run its code. */
    private static final class OwnQueue extends ConcurrentLinkedQueue<Object> {
        private static final long serialVersionUID = 1L;
    }

    @Test
    void aFutureInACollectionOutsideTheJdkIsLeftAlone() throws Throwable {
        Queue<Object> queue = new OwnQueue();
        List<Violation> found = findingsWhen(future -> AgentCollectionHooks.queueOffer(queue, future));
        assertTrue(found.isEmpty(), "the run must not walk a user's collection after its last round: " + found);
    }

    @Test
    void aStoredFutureTakenBackOutIsNotReported() throws Throwable {
        Map<Object, Object> pending = new ConcurrentHashMap<>();
        List<Violation> found = findingsWhen(future -> {
            long key = KEYS.incrementAndGet();
            AgentCollectionHooks.mapPut(pending, key, future);
            AgentCollectionHooks.mapRemove(pending, key);
        });
        assertTrue(found.isEmpty(), "a cancelled request: nobody can reach its future any more (#1803): " + found);
    }

    @Test
    void aStoredFutureReplacedInTheMapIsNotReported() throws Throwable {
        Map<Object, Object> pending = new ConcurrentHashMap<>();
        List<Violation> found = findingsWhen(future -> {
            long key = KEYS.incrementAndGet();
            AgentCollectionHooks.mapPut(pending, key, future);
            AgentCollectionHooks.mapPut(pending, key, "answered");
        });
        assertTrue(found.isEmpty(), "the map holds something else under that key now (#1803): " + found);
    }

    @Test
    void aStoredFutureThatIsCompletedIsNotReported() throws Throwable {
        Map<Object, Object> pending = new ConcurrentHashMap<>();
        List<Violation> found = findingsWhen(future -> {
            AgentCollectionHooks.mapPut(pending, KEYS.incrementAndGet(), future);
            future.complete("pong");
        });
        assertTrue(found.isEmpty(), "the reply came: " + found);
    }

    @Test
    void aPendingFutureWithAStepChainedToItIsReported() throws Throwable {
        assertCounts(6, findingsWhen(future -> future.thenApply(value -> value)),
                "the chained step never runs");
    }

    @Test
    void aPendingFutureAThreadIsWaitingOnIsReported() throws Throwable {
        assertCounts(6, findingsWhen(future -> {
            // not woven, as in a library outside includes=: the future itself knows of the waiter
            Thread waiter = new Thread(future::join);
            waiter.setDaemon(true);
            waiter.start();
            while (waiter.getState() != Thread.State.WAITING) {
                Thread.onSpinWait();
            }
        }), "a thread is stuck in join");
    }

    @Test
    void aWaitOnAFutureThatIsCompletedLaterIsNotReported() throws Throwable {
        List<Violation> found = findingsWhen(future -> {
            waitBriefly(future);
            future.complete("late");
        });
        assertTrue(found.isEmpty(), "it was completed in the end: " + found);
    }

    @Test
    void aFutureTheTestNamedIsReportedWithoutAWait() throws Throwable {
        assertCounts(6, findingsWhen(future -> AsyncTestContext.completableFutureCompletionLeakDetector()
                .recordFutureCreated(future, "mine")), "the test asked for this one to be checked");
    }

    @Test
    void registeringAFutureAgainKeepsWhatWasRecordedAboutIt() {
        CompletableFutureCompletionLeakDetector detector = new CompletableFutureCompletionLeakDetector();
        CompletableFuture<String> future = new CompletableFuture<>();
        detector.recordFutureCreated(future, "shared");
        detector.recordFutureCompleted(future, "shared");
        detector.recordFutureCreated(future, "shared");
        assertFalse(detector.hasLeaks(), "another worker registering it does not undo the completion");
    }

    @Test
    void aFutureTheAgentSawFirstIsReportedUnderTheNameTheTestGives() {
        CompletableFutureCompletionLeakDetector detector = new CompletableFutureCompletionLeakDetector();
        CompletableFuture<String> future = new CompletableFuture<>();
        detector.recordObservedFutureCreated(future);
        detector.recordFutureCreated(future, "lookup");
        String report = detector.analyze().toString();
        assertTrue(report.contains("lookup"), report);
    }

    @Test
    void theCountOfLeaksLeavesOutFuturesNothingWaitsOn() {
        CompletableFutureCompletionLeakDetector detector = new CompletableFutureCompletionLeakDetector();
        CompletableFuture<String> dropped = new CompletableFuture<>();
        CompletableFuture<String> awaited = new CompletableFuture<>();
        detector.recordObservedFutureCreated(dropped);
        detector.recordObservedFutureCreated(awaited);
        assertFalse(detector.hasLeaks());
        detector.recordObservedWait(awaited);
        assertTrue(detector.hasLeaks());
        assertEquals(1, detector.getLeakCount());
        awaited.complete("done");
        assertEquals(0, detector.getLeakCount());
    }

    @Test
    void aFutureLeftPendingOnTheExceptionPathIsReported() throws Throwable {
        List<Violation> found = leakFindings(false);
        assertFalse(found.isEmpty(),
                "a woven future the exception path never completed must be reported with no"
                        + " recordFutureCreated call");
    }

    @Test
    void aFutureCompletedOnEveryPathIsNot() throws Throwable {
        List<Violation> found = leakFindings(true);
        assertTrue(found.isEmpty(), "completeExceptionally completes the future: " + found);
    }
}
