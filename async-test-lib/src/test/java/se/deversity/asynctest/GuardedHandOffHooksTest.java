package se.deversity.asynctest;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.diagnostics.HeldLocks;
import se.deversity.asynctest.diagnostics.RaceConditionDetector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * An object put into a plain collection under a lock, and taken out of it under the same lock, comes after everything the
 * thread that put it there did (#1752), whichever method put it there and whichever took it.
 *
 * <p>The agent's {@code LockGuardedCollectionHandOffWeavingTest} runs the pools this came from. This goes through every
 * hook that makes one of the two halves: one without its half still stores and returns the right object, and a pool that
 * uses that method is reported as a race again.
 */
class GuardedHandOffHooksTest {

    private static final Object LOCK = new Object();
    private static final Object OTHER_LOCK = new Object();

    /** A way to hand one object over: a container, concurrent or plain, a call that puts the object in, and one that takes it out. */
    private record HandOff(Function<Boolean, Object> container, BiConsumer<Object, Object> put, Function<Object, Object> take) {
    }

    private static final Map<String, HandOff> HAND_OFFS = new LinkedHashMap<>();

    static {
        put("Collection.add", List.of(), AgentCollectionHooks::collectionAdd);
        put("Collection.addAll", List.of(), (list, one) -> AgentCollectionHooks.collectionAddAll(list, List.of(one)));
        put("List.add(int, E)", List.of(), (list, one) -> AgentCollectionHooks.listAddAt(list, 0, one));
        put("List.set", List.of("taken"), (list, one) -> AgentCollectionHooks.listSet(list, 0, one));
        put("List.replaceAll", List.of("taken"),
                (list, one) -> AgentCollectionHooks.listReplaceAll(list, old -> one));
        put("ListIterator.set", List.of("taken"), (list, one) -> {
            ListIterator<Object> walk = AgentCollectionHooks.listListIterator(list);
            walk.next();
            if (list instanceof CopyOnWriteArrayList) {
                AgentCollectionHooks.listSet(list, 0, one); // its iterator refuses to
            } else {
                walk.set(one);
            }
        });
        put("ListIterator.add", List.of(), (list, one) -> {
            if (list instanceof CopyOnWriteArrayList) {
                AgentCollectionHooks.listAddAt(list, 0, one);
            } else {
                AgentCollectionHooks.listListIterator(list).add(one);
            }
        });
        take("ListIterator.previous", list -> AgentCollectionHooks.listListIterator(list, 1).previous());
        take("Iterator.forEachRemaining",
                list -> heard(each -> AgentCollectionHooks.iterableIterator(list).forEachRemaining(each)));
        take("ListIterator.forEachRemaining",
                list -> heard(each -> AgentCollectionHooks.listListIterator(list).forEachRemaining(each)));
        take("Collection.addAll, out of it", list -> {
            List<Object> copy = new ArrayList<>();
            AgentCollectionHooks.collectionAddAll(copy, list);
            return copy.get(0);
        });
        take("Queue.addAll, out of it", list -> {
            Deque<Object> copy = new ArrayDeque<>();
            AgentCollectionHooks.collectionAddAll(copy, list);
            return copy.getFirst();
        });
        take("new ArrayList(source)", list -> copied(list, new ArrayList<>(list)).get(0));
        take("List.copyOf(source)", list -> copied(list, List.copyOf(list)).get(0));
        take("List.getFirst", AgentCollectionHooks::listGetFirst);
        take("List.getLast", AgentCollectionHooks::listGetLast);
        take("List.set, the element before", list -> AgentCollectionHooks.listSet(list, 0, "next"));
        take("Iterable.iterator", list -> AgentCollectionHooks.iterableIterator(list).next());
        take("Iterable.forEach", list -> heard(each -> AgentCollectionHooks.iterableForEach(list, each)));
        take("List.listIterator", list -> AgentCollectionHooks.listListIterator(list).next());
        take("Collection.stream", list -> AgentCollectionHooks.collectionStream(list).toList().get(0));
        take("Collection.toArray", list -> AgentCollectionHooks.collectionToArray(list)[0]);
        take("Collection.toArray(T[])", list -> AgentCollectionHooks.collectionToArray(list, new Object[1])[0]);
        take("Collection.toArray(IntFunction)", list -> AgentCollectionHooks.collectionToArray(list, Object[]::new)[0]);
        take("Collection.removeIf", list -> heard(each -> AgentCollectionHooks.collectionRemoveIf(list, one -> {
            each.accept(one);
            return true;
        })));
        take("List.get", list -> AgentCollectionHooks.listGet(list, 0));
        take("List.remove(int)", list -> AgentCollectionHooks.listRemoveAt(list, 0));

        putInDeque("Queue.add", AgentCollectionHooks::collectionAdd);
        putInDeque("Queue.addAll", (queue, one) -> AgentCollectionHooks.collectionAddAll(queue, List.of(one)));
        putInDeque("Queue.offer", AgentCollectionHooks::queueOffer);
        putInDeque("Deque.offerFirst", AgentCollectionHooks::dequeOfferFirst);
        putInDeque("Deque.offerLast", AgentCollectionHooks::dequeOfferLast);
        putInDeque("Deque.addFirst", AgentCollectionHooks::dequeAddFirst);
        putInDeque("Deque.addLast", AgentCollectionHooks::dequeAddLast);
        putInDeque("Deque.push", AgentCollectionHooks::dequePush);
        takeFromDeque("Queue.poll", AgentCollectionHooks::queuePoll);
        takeFromDeque("Queue.poll, not looked at first", AgentCollectionHooks::queuePollUnchecked);
        takeFromDeque("Queue.peek", AgentCollectionHooks::queuePeek);
        takeFromDeque("Queue.element", AgentCollectionHooks::queueElement);
        takeFromDeque("Deque.peekFirst", AgentCollectionHooks::dequePeekFirst);
        takeFromDeque("Deque.peekLast", AgentCollectionHooks::dequePeekLast);
        takeFromDeque("Deque.getFirst", AgentCollectionHooks::dequeGetFirst);
        takeFromDeque("Deque.getLast", AgentCollectionHooks::dequeGetLast);
        takeFromDeque("Deque.descendingIterator", deque -> AgentCollectionHooks.dequeDescendingIterator(deque).next());
        takeFromDeque("Queue.remove", AgentCollectionHooks::queueRemove);
        takeFromDeque("Deque.pollFirst", AgentCollectionHooks::dequePollFirst);
        takeFromDeque("Deque.pollLast", AgentCollectionHooks::dequePollLast);
        takeFromDeque("Deque.removeFirst", AgentCollectionHooks::dequeRemoveFirst);
        takeFromDeque("Deque.removeLast", AgentCollectionHooks::dequeRemoveLast);
        takeFromDeque("Deque.pop", AgentCollectionHooks::dequePop);

        putInMap("Map.put", Map.of(), (map, one) -> AgentCollectionHooks.mapPut(map, "k", one));
        putInMap("Map.putIfAbsent", Map.of(), (map, one) -> AgentCollectionHooks.mapPutIfAbsent(map, "k", one));
        putInMap("Map.replace", Map.of("k", "old"), (map, one) -> AgentCollectionHooks.mapReplace(map, "k", one));
        putInMap("Map.replace(K, V, V)", Map.of("k", "old"),
                (map, one) -> AgentCollectionHooks.mapReplace(map, "k", "old", one));
        putInMap("Map.putAll", Map.of(), (map, one) -> AgentCollectionHooks.mapPutAll(map, Map.of("k", one)));
        putInMap("Map.compute", Map.of(), (map, one) -> AgentCollectionHooks.mapCompute(map, "k", (key, old) -> one));
        putInMap("Map.computeIfAbsent", Map.of(),
                (map, one) -> AgentCollectionHooks.mapComputeIfAbsent(map, "k", key -> one));
        putInMap("Map.computeIfPresent", Map.of("k", "old"),
                (map, one) -> AgentCollectionHooks.mapComputeIfPresent(map, "k", (key, old) -> one));
        putInMap("Map.merge", Map.of(), (map, one) -> AgentCollectionHooks.mapMerge(map, "k", one, (old, next) -> next));
        putInMap("Map.replaceAll", Map.of("k", "old"),
                (map, one) -> AgentCollectionHooks.mapReplaceAll(map, (key, old) -> one));
        takeFromMap("Map.getOrDefault", map -> AgentCollectionHooks.mapGetOrDefault(map, "k", "none"));
        takeFromMap("Map.put, the value before", map -> AgentCollectionHooks.mapPut(map, "k", "next"));
        takeFromMap("Map.putIfAbsent, the value there", map -> AgentCollectionHooks.mapPutIfAbsent(map, "k", "next"));
        takeFromMap("Map.replace, the value before", map -> AgentCollectionHooks.mapReplace(map, "k", "next"));
        takeFromMap("Map.computeIfAbsent, the value there",
                map -> AgentCollectionHooks.mapComputeIfAbsent(map, "k", key -> "none"));
        takeFromMap("Map.compute, the value before", map -> heard(each -> AgentCollectionHooks.mapCompute(map, "k",
                (key, old) -> {
                    each.accept(old);
                    return old;
                })));
        takeFromMap("Map.forEach", map -> heard(each -> AgentCollectionHooks.mapForEach(map, (key, one) -> each.accept(one))));
        takeFromMap("Map.values, iterated", map -> AgentCollectionHooks.iterableIterator(AgentCollectionHooks.mapValues(map)).next());
        takeFromMap("Map.entrySet, iterated", map -> entry(AgentCollectionHooks.iterableIterator(
                asObjects(AgentCollectionHooks.mapEntrySet(map))).next()));
        takeFromMap("Map.values().toArray",
                map -> AgentCollectionHooks.collectionToArray(AgentCollectionHooks.mapValues(map))[0]);
        takeFromMap("Map.putAll, out of it", map -> {
            Map<Object, Object> copy = new HashMap<>();
            AgentCollectionHooks.mapPutAll(copy, map);
            return copy.get("k");
        });
        takeFromMap("new HashMap(source)", map -> copied(map, new HashMap<>(map)).get("k"));
        takeFromMap("new ArrayList(map.values())", map -> {
            Collection<Object> values = AgentCollectionHooks.mapValues(map);
            return copied(values, new ArrayList<>(values)).get(0);
        });
        takeFromNavigableMap("NavigableMap.firstEntry", AgentCollectionHooks::navigableFirstEntry);
        takeFromNavigableMap("NavigableMap.lastEntry", AgentCollectionHooks::navigableLastEntry);
        takeFromNavigableMap("NavigableMap.floorEntry", map -> AgentCollectionHooks.navigableFloorEntry(map, "k"));
        takeFromNavigableMap("NavigableMap.ceilingEntry", map -> AgentCollectionHooks.navigableCeilingEntry(map, "k"));
        takeFromNavigableMap("NavigableMap.lowerEntry", map -> AgentCollectionHooks.navigableLowerEntry(map, "l"));
        takeFromNavigableMap("NavigableMap.higherEntry", map -> AgentCollectionHooks.navigableHigherEntry(map, "j"));
        takeFromNavigableMap("NavigableMap.pollFirstEntry", AgentCollectionHooks::navigablePollFirstEntry);
        takeFromNavigableMap("NavigableMap.pollLastEntry", AgentCollectionHooks::navigablePollLastEntry);
        takeFromNavigableSet("SortedSet.first", AgentCollectionHooks::sortedSetFirst);
        takeFromNavigableSet("SortedSet.last", AgentCollectionHooks::sortedSetLast);
        takeFromNavigableSet("NavigableSet.floor", set -> AgentCollectionHooks.navigableSetFloor(set, "any"));
        takeFromNavigableSet("NavigableSet.ceiling", set -> AgentCollectionHooks.navigableSetCeiling(set, "any"));
        takeFromNavigableSet("NavigableSet.pollFirst", AgentCollectionHooks::navigableSetPollFirst);
        takeFromNavigableSet("NavigableSet.pollLast", AgentCollectionHooks::navigableSetPollLast);
        takeFromMap("Map.get", map -> AgentCollectionHooks.mapGet(map, "k"));
        takeFromMap("Map.remove", map -> AgentCollectionHooks.mapRemove(map, "k"));
    }

    /** {@return {@code copy}, after what woven code tells the library around the call that made it (#2374)} */
    private static <C> C copied(Object source, C copy) {
        AgentCopyHooks.copying(source);
        AgentCopyHooks.copied(source, copy);
        return copy;
    }

    private static Object heard(Consumer<Consumer<Object>> walk) {
        AtomicReference<Object> heard = new AtomicReference<>();
        walk.accept(heard::setPlain);
        return heard.getPlain();
    }

    @SuppressWarnings("unchecked")
    private static Collection<Object> asObjects(Collection<?> entries) {
        return (Collection<Object>) entries;
    }

    private static Object entry(Object entry) {
        return ((Map.Entry<?, ?>) entry).getValue();
    }

    private static List<Object> list(boolean concurrent, List<Object> before) {
        return concurrent ? new CopyOnWriteArrayList<>(before) : new ArrayList<>(before);
    }

    private static Deque<Object> deque(boolean concurrent) {
        return concurrent ? new ConcurrentLinkedDeque<>() : new ArrayDeque<>();
    }

    private static Map<Object, Object> map(boolean concurrent, Map<Object, Object> before) {
        return concurrent ? new ConcurrentHashMap<>(before) : new HashMap<>(before);
    }

    private static void put(String name, List<Object> before, BiConsumer<List<Object>, Object> put) {
        add(name, concurrent -> list(concurrent, before), put, (List<Object> from) -> AgentCollectionHooks.listRemoveAt(from, 0));
    }

    private static void take(String name, Function<List<Object>, Object> take) {
        add(name, concurrent -> list(concurrent, List.of()), (Collection<Object> list, Object one) -> AgentCollectionHooks.collectionAdd(list, one), take);
    }

    private static void putInDeque(String name, BiConsumer<Deque<Object>, Object> put) {
        add(name, GuardedHandOffHooksTest::deque, put, (Deque<Object> deque) -> AgentCollectionHooks.queuePoll(deque));
    }

    private static void takeFromDeque(String name, Function<Deque<Object>, Object> take) {
        add(name, GuardedHandOffHooksTest::deque, (Deque<Object> deque, Object one) -> AgentCollectionHooks.queueOffer(deque, one), take);
    }

    private static void putInMap(String name, Map<Object, Object> before, BiConsumer<Map<Object, Object>, Object> put) {
        add(name, concurrent -> map(concurrent, before), put, (Map<Object, Object> map) -> AgentCollectionHooks.mapGet(map, "k"));
    }

    private static void takeFromMap(String name, Function<Map<Object, Object>, Object> take) {
        add(name, concurrent -> map(concurrent, Map.of()), (Map<Object, Object> map, Object one) -> AgentCollectionHooks.mapPut(map, "k", one), take);
    }

    private static void takeFromNavigableMap(String name,
                                             Function<NavigableMap<Object, Object>, Map.Entry<Object, Object>> take) {
        add(name, concurrent -> concurrent ? new ConcurrentSkipListMap<>() : new TreeMap<>(),
                (Map<Object, Object> map, Object one) -> AgentCollectionHooks.mapPut(map, "k", one),
                (NavigableMap<Object, Object> map) -> take.apply(map).getValue());
    }

    private static void takeFromNavigableSet(String name, Function<NavigableSet<Object>, Object> take) {
        add(name, concurrent -> concurrent ? new ConcurrentSkipListSet<>((a, b) -> 0) : new TreeSet<>((a, b) -> 0),
                (Collection<Object> set, Object one) -> AgentCollectionHooks.collectionAdd(set, one), take);
    }

    /** {@code P} and {@code T} are what the two calls are declared on, which the container made for them is. */
    @SuppressWarnings("unchecked")
    private static <P, T> void add(String name, Function<Boolean, Object> container, BiConsumer<P, Object> put,
                                   Function<T, Object> take) {
        HAND_OFFS.put(name, new HandOff(container, (into, one) -> put.accept((P) into, one),
                from -> take.apply((T) from)));
    }

    /** {@return the hand-offs after which the update of the object is still reported} */
    private static List<String> reported(boolean concurrent, @Nullable Object putUnder, @Nullable Object takenUnder) throws InterruptedException {
        List<String> reported = new ArrayList<>();
        for (Map.Entry<String, HandOff> each : HAND_OFFS.entrySet()) {
            HandOff way = each.getValue();
            RaceConditionDetector detector = new RaceConditionDetector();
            Object container = way.container().apply(concurrent);
            int[] box = new int[1];
            onAThread(each.getKey(), () -> {
                box[0] = 1;
                detector.recordFieldWrite(box, "value");
                under(putUnder, () -> way.put().accept(container, box));
            });
            onAThread(each.getKey(), () -> {
                under(takenUnder, () -> assertSame(box, way.take().apply(container)));
                detector.recordFieldRead(box, "value");
                box[0]++;
                detector.recordFieldWrite(box, "value");
            });
            if (detector.analyzeRaceConditions().hasIssues()) {
                reported.add(each.getKey());
            }
        }
        return reported;
    }

    /** What a woven {@code synchronized} block around {@code call} tells the library. */
    private static void under(@Nullable Object lock, Runnable call) {
        if (lock == null) {
            call.run();
            return;
        }
        HeldLocks.acquired(lock);
        try {
            call.run();
        } finally {
            HeldLocks.released(lock);
        }
    }

    /** Nothing tells the model that the threads run one after the other, so the hand-off is the only edge there is. */
    private static void onAThread(String name, Runnable body) throws InterruptedException {
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread thread = new Thread(body);
        thread.setUncaughtExceptionHandler((which, failure) -> failed.set(failure));
        thread.start();
        thread.join();
        if (failed.get() != null) {
            throw new AssertionError(name + " failed, so nothing was measured", failed.get());
        }
    }

    @Test
    @DisplayName("an object put in and taken out under one lock is ordered, whichever calls did it")
    void oneLockHandsTheObjectOver() throws InterruptedException {
        assertEquals(List.of(), reported(false, LOCK, LOCK));
    }

    @Test
    @DisplayName("under two locks nothing is handed over, whichever calls did it")
    void twoLocksHandNothingOver() throws InterruptedException {
        assertEquals(List.copyOf(HAND_OFFS.keySet()), reported(false, LOCK, OTHER_LOCK));
    }

    @Test
    @DisplayName("a concurrent container hands the object over with no lock, whichever calls did it")
    void aConcurrentContainerNeedsNoLock() throws InterruptedException {
        assertEquals(List.of(), reported(true, null, null));
    }

    @Test
    @DisplayName("a plain container hands nothing over without a lock, whichever calls did it")
    void aPlainContainerNeedsOne() throws InterruptedException {
        assertEquals(List.copyOf(HAND_OFFS.keySet()), reported(false, null, null));
    }
}
