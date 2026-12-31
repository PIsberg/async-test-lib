package se.deversity.asynctest.agent;

import java.util.BitSet;
import java.util.Deque;
import java.util.function.Predicate;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.SortedSet;
import java.util.Stack;
import java.util.Vector;
import java.util.Queue;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.Comparator;
import java.util.function.BiFunction;
import java.util.function.BiConsumer;
import java.util.concurrent.BlockingDeque;
import java.util.concurrent.TimeUnit;

import se.deversity.asynctest.agent.SubstitutionTable.Entry;

/** The rows for {@code java.util} collections and maps, whose hooks are {@code AgentCollectionHooks}. */
final class CollectionSubstitutionTable {

    private CollectionSubstitutionTable() {
    }

    /** The collection table: what is done to a map, a list, a set, a queue, a deque or an iterator. */
    static final List<Entry> ENTRIES = SubstitutionTable.withNarrowed(List.of(
            Entry.call(Map.class, "put", "mapPut", Object.class, Object.class),
            // EnumMap narrows put's key to Enum, so a call compiled against the class carries a
            // descriptor the row above does not match. Its other methods keep Map's.
            Entry.call(java.util.EnumMap.class, "put", "enumMapPut", Enum.class, Object.class),
            Entry.call(Map.class, "get", "mapGet", Object.class),
            Entry.call(Map.class, "remove", "mapRemove", Object.class),
            // The conditional two-argument removal, which is a mutation like its sibling (#440).
            Entry.call(Map.class, "remove", "mapRemove", Object.class, Object.class),
            // The whole-map removal, for the values put back over it (#1945).
            Entry.call(Map.class, "clear", "mapClear"),
            Entry.call(Map.class, "containsKey", "mapContainsKey", Object.class),
            // The keyless checks of a check-then-act, if (map.size() < LIMIT) map.put(k, v) (#1249).
            Entry.call(Map.class, "size", "mapSize"),
            Entry.call(Map.class, "isEmpty", "mapIsEmpty"),
            // The atomic per-key updates (#1245): the hook holds a per-(map, key) stand-in for the
            // lock a ConcurrentHashMap takes inside the JDK, and calls any other map as is.
            Entry.call(Map.class, "compute", "mapCompute", Object.class, BiFunction.class),
            Entry.call(Map.class, "computeIfPresent", "mapComputeIfPresent", Object.class,
                    BiFunction.class),
            Entry.call(Map.class, "computeIfAbsent", "mapComputeIfAbsent", Object.class,
                    Function.class),
            Entry.call(Map.class, "merge", "mapMerge", Object.class, Object.class, BiFunction.class),
            // The other ways a value goes into or comes out of a map that publishes it (#1294).
            Entry.call(Map.class, "putIfAbsent", "mapPutIfAbsent", Object.class, Object.class),
            // The rest of the keyed writes, and Properties' string forms of get and put (#2095).
            Entry.call(Map.class, "replace", "mapReplace", Object.class, Object.class),
            Entry.call(Map.class, "replace", "mapReplace", Object.class, Object.class, Object.class),
            Entry.call(Map.class, "putAll", "mapPutAll", Map.class),
            Entry.call(java.util.Properties.class, "getProperty", "propertiesGetProperty", String.class),
            Entry.call(java.util.Properties.class, "getProperty", "propertiesGetProperty", String.class,
                    String.class),
            Entry.call(java.util.Properties.class, "setProperty", "propertiesSetProperty", String.class,
                    String.class),
            Entry.call(Map.class, "getOrDefault", "mapGetOrDefault", Object.class, Object.class),
            Entry.call(Map.class, "forEach", "mapForEach", BiConsumer.class),
            Entry.call(Iterable.class, "forEach", "iterableForEach", Consumer.class),
            Entry.call(Deque.class, "peekFirst", "dequePeekFirst"),
            Entry.call(Deque.class, "peekLast", "dequePeekLast"),
            // A sorted map's navigation reads, whose entries carry the value a put published (#1294).
            Entry.call(NavigableMap.class, "firstEntry", "navigableFirstEntry"),
            Entry.call(NavigableMap.class, "lastEntry", "navigableLastEntry"),
            Entry.call(NavigableMap.class, "floorEntry", "navigableFloorEntry", Object.class),
            Entry.call(NavigableMap.class, "ceilingEntry", "navigableCeilingEntry", Object.class),
            Entry.call(NavigableMap.class, "lowerEntry", "navigableLowerEntry", Object.class),
            Entry.call(NavigableMap.class, "higherEntry", "navigableHigherEntry", Object.class),
            Entry.call(NavigableMap.class, "pollFirstEntry", "navigablePollFirstEntry"),
            Entry.call(NavigableMap.class, "pollLastEntry", "navigablePollLastEntry"),
            // The reads of one element, or of all of them, that a thread-safe collection hands
            // out by another name than get, peek or iterator (#1294).
            Entry.call(Vector.class, "elementAt", "vectorElementAt", int.class),
            Entry.call(Vector.class, "firstElement", "vectorFirstElement"),
            Entry.call(Vector.class, "lastElement", "vectorLastElement"),
            Entry.call(Stack.class, "push", "stackPush", Object.class),
            Entry.call(Stack.class, "peek", "stackPeek"),
            Entry.call(Stack.class, "pop", "stackPop"),
            Entry.call(Deque.class, "getFirst", "dequeGetFirst"),
            Entry.call(Deque.class, "getLast", "dequeGetLast"),
            Entry.call(Deque.class, "descendingIterator", "dequeDescendingIterator"),
            Entry.call(List.class, "getFirst", "listGetFirst"),
            Entry.call(List.class, "getLast", "listGetLast"),
            Entry.call(SortedSet.class, "first", "sortedSetFirst"),
            Entry.call(SortedSet.class, "last", "sortedSetLast"),
            Entry.call(NavigableSet.class, "floor", "navigableSetFloor", Object.class),
            Entry.call(NavigableSet.class, "ceiling", "navigableSetCeiling", Object.class),
            Entry.call(NavigableSet.class, "lower", "navigableSetLower", Object.class),
            Entry.call(NavigableSet.class, "higher", "navigableSetHigher", Object.class),
            Entry.call(NavigableSet.class, "pollFirst", "navigableSetPollFirst"),
            Entry.call(NavigableSet.class, "pollLast", "navigableSetPollLast"),
            Entry.call(Collection.class, "toArray", "collectionToArray"),
            Entry.call(Collection.class, "toArray", "collectionToArray", Object[].class),
            Entry.call(Collection.class, "toArray", "collectionToArray", IntFunction.class),
            Entry.call(Collection.class, "parallelStream", "collectionParallelStream"),
            Entry.call(List.class, "listIterator", "listListIterator"),
            Entry.call(List.class, "listIterator", "listListIterator", int.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "elements", "concurrentMapElements"),
            Entry.call(java.util.Hashtable.class, "elements", "hashtableElements"),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "keys", "concurrentMapKeys"),
            Entry.call(java.util.Hashtable.class, "keys", "hashtableKeys"),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "search", "concurrentMapSearch",
                    long.class, BiFunction.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "reduceValues",
                    "concurrentMapReduceValues", long.class, BiFunction.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "reduceValues",
                    "concurrentMapReduceValues", long.class, Function.class, BiFunction.class),
            // The rest of the bulk reads: what each returns is received too (#1375).
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "searchValues",
                    "concurrentMapSearchValues", long.class, Function.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "searchKeys",
                    "concurrentMapSearchKeys", long.class, Function.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "searchEntries",
                    "concurrentMapSearchEntries", long.class, Function.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "reduce",
                    "concurrentMapReduce", long.class, BiFunction.class, BiFunction.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "reduceKeys",
                    "concurrentMapReduceKeys", long.class, BiFunction.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "reduceKeys",
                    "concurrentMapReduceKeys", long.class, Function.class, BiFunction.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "reduceEntries",
                    "concurrentMapReduceEntries", long.class, BiFunction.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "reduceEntries",
                    "concurrentMapReduceEntries", long.class, Function.class, BiFunction.class),
            // A BitSet is neither a Collection nor a Map, and as unsafe to share as either:
            // set is a read-modify-write of one long word (#1297).
            Entry.call(BitSet.class, "set", "bitSetSet", int.class),
            Entry.call(BitSet.class, "set", "bitSetSet", int.class, boolean.class),
            Entry.call(BitSet.class, "set", "bitSetSet", int.class, int.class),
            Entry.call(BitSet.class, "set", "bitSetSet", int.class, int.class, boolean.class),
            Entry.call(BitSet.class, "clear", "bitSetClear", int.class),
            Entry.call(BitSet.class, "clear", "bitSetClear", int.class, int.class),
            Entry.call(BitSet.class, "clear", "bitSetClear"),
            Entry.call(BitSet.class, "flip", "bitSetFlip", int.class),
            Entry.call(BitSet.class, "flip", "bitSetFlip", int.class, int.class),
            Entry.call(BitSet.class, "and", "bitSetAnd", BitSet.class),
            Entry.call(BitSet.class, "or", "bitSetOr", BitSet.class),
            Entry.call(BitSet.class, "xor", "bitSetXor", BitSet.class),
            Entry.call(BitSet.class, "andNot", "bitSetAndNot", BitSet.class),
            Entry.call(BitSet.class, "get", "bitSetGet", int.class),
            Entry.call(BitSet.class, "get", "bitSetGet", int.class, int.class),
            Entry.call(BitSet.class, "cardinality", "bitSetCardinality"),
            Entry.call(BitSet.class, "nextSetBit", "bitSetNextSetBit", int.class),
            Entry.call(BitSet.class, "nextClearBit", "bitSetNextClearBit", int.class),
            Entry.call(BitSet.class, "length", "bitSetLength"),
            Entry.call(BitSet.class, "isEmpty", "bitSetIsEmpty"),
            // The reads #1305 left out (#1306); and/or/xor/andNot and intersects also record
            // their argument as read, in the hook.
            Entry.call(BitSet.class, "previousSetBit", "bitSetPreviousSetBit", int.class),
            Entry.call(BitSet.class, "previousClearBit", "bitSetPreviousClearBit", int.class),
            Entry.call(BitSet.class, "intersects", "bitSetIntersects", BitSet.class),
            Entry.call(BitSet.class, "size", "bitSetSize"),
            Entry.call(BitSet.class, "stream", "bitSetStream"),
            Entry.call(BitSet.class, "toLongArray", "bitSetToLongArray"),
            Entry.call(BitSet.class, "toByteArray", "bitSetToByteArray"),
            Entry.call(BitSet.class, "equals", "bitSetEquals", Object.class),
            Entry.call(BitSet.class, "hashCode", "bitSetHashCode"),
            Entry.call(BitSet.class, "clone", "bitSetClone"),
            // Iteration, and where a synchronized map's views come from: a wrapper from
            // Collections.synchronized* must be iterated under the monitor it synchronizes on,
            // which for a map's view is the map's.
            Entry.call(Iterable.class, "iterator", "iterableIterator"),
            Entry.call(Collection.class, "stream", "collectionStream"),
            Entry.call(Map.class, "keySet", "mapKeySet"),
            Entry.call(Map.class, "values", "mapValues"),
            Entry.call(Map.class, "entrySet", "mapEntrySet"),
            // Every row that offers into or takes out of a queue has a synchronized-method
            // variant. A plain deque hands an element over only under a lock both sides share, and
            // a synchronized method's monitor has no instruction HeldLocks could see (#796).
            Entry.call(Collection.class, "add", "collectionAdd", Object.class)
                    .whenSynchronized("collectionAdd"),
            Entry.call(Collection.class, "remove", "collectionRemove", Object.class)
                    .whenSynchronized("collectionRemove"),
            Entry.call(Collection.class, "contains", "collectionContains", Object.class),
            Entry.call(Collection.class, "clear", "collectionClear"),
            Entry.call(List.class, "get", "listGet", int.class),
            Entry.call(List.class, "set", "listSet", int.class, Object.class),
            // The index forms a pool kept in a list uses (#1752).
            Entry.call(List.class, "add", "listAddAt", int.class, Object.class),
            Entry.call(List.class, "remove", "listRemoveAt", int.class),
            Entry.call(Queue.class, "offer", "queueOffer", Object.class)
                    .whenSynchronized("queueOffer"),
            Entry.call(Queue.class, "poll", "queuePoll")
                    .whenSynchronized("queuePoll"),
            Entry.call(Queue.class, "peek", "queuePeek"),
            // The check halves of a queue check-then-act, beside peek, and element, an act that
            // reads the head a check vouched for (#1249).
            Entry.call(Queue.class, "isEmpty", "queueIsEmpty"),
            Entry.call(Queue.class, "element", "queueElement"),
            // The entry and removal forms #664 left unwoven (#692). An element that went in
            // through one of these had no recorded offer, so every thread got the #557 excuse,
            // and one that came out through one of these was never a take, so the remover's own
            // accesses read as an alias's.
            Entry.call(Collection.class, "addAll", "collectionAddAll", Collection.class)
                    .whenSynchronized("collectionAddAll"),
            Entry.call(Collection.class, "removeIf", "collectionRemoveIf", Predicate.class),
            // What these call runs under a synchronized wrapper's lock, like forEach (#2269).
            Entry.call(List.class, "sort", "listSort", Comparator.class),
            Entry.staticCall(Collections.class, "sort", "collectionsSort", List.class),
            Entry.staticCall(Collections.class, "sort", "collectionsSort", List.class, Comparator.class),
            Entry.call(List.class, "replaceAll", "listReplaceAll", java.util.function.UnaryOperator.class),
            Entry.call(Map.class, "replaceAll", "mapReplaceAll", BiFunction.class),
            Entry.call(Queue.class, "remove", "queueRemove")
                    .whenSynchronized("queueRemove"),
            Entry.call(Deque.class, "offerFirst", "dequeOfferFirst", Object.class)
                    .whenSynchronized("dequeOfferFirst"),
            Entry.call(Deque.class, "offerLast", "dequeOfferLast", Object.class)
                    .whenSynchronized("dequeOfferLast"),
            Entry.call(Deque.class, "addFirst", "dequeAddFirst", Object.class)
                    .whenSynchronized("dequeAddFirst"),
            Entry.call(Deque.class, "addLast", "dequeAddLast", Object.class)
                    .whenSynchronized("dequeAddLast"),
            Entry.call(Deque.class, "push", "dequePush", Object.class)
                    .whenSynchronized("dequePush"),
            Entry.call(Deque.class, "pollFirst", "dequePollFirst")
                    .whenSynchronized("dequePollFirst"),
            Entry.call(Deque.class, "pollLast", "dequePollLast")
                    .whenSynchronized("dequePollLast"),
            Entry.call(Deque.class, "removeFirst", "dequeRemoveFirst")
                    .whenSynchronized("dequeRemoveFirst"),
            Entry.call(Deque.class, "removeLast", "dequeRemoveLast")
                    .whenSynchronized("dequeRemoveLast"),
            Entry.call(Deque.class, "pop", "dequePop")
                    .whenSynchronized("dequePop"),
            // The blocking and timed forms only BlockingDeque declares. Its untimed offerFirst,
            // offerLast, pollFirst and pollLast are Deque's, woven by the entries above.
            Entry.call(BlockingDeque.class, "putFirst", "blockingDequePutFirst", Object.class),
            Entry.call(BlockingDeque.class, "putLast", "blockingDequePutLast", Object.class),
            Entry.call(BlockingDeque.class, "offerFirst", "blockingDequeOfferFirst",
                    Object.class, long.class, TimeUnit.class),
            Entry.call(BlockingDeque.class, "offerLast", "blockingDequeOfferLast",
                    Object.class, long.class, TimeUnit.class),
            Entry.call(BlockingDeque.class, "takeFirst", "blockingDequeTakeFirst"),
            Entry.call(BlockingDeque.class, "takeLast", "blockingDequeTakeLast"),
            Entry.call(BlockingDeque.class, "pollFirst", "blockingDequePollFirst",
                    long.class, TimeUnit.class),
            Entry.call(BlockingDeque.class, "pollLast", "blockingDequePollLast",
                    long.class, TimeUnit.class)));
}
