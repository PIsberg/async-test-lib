package se.deversity.asynctest.agent;

import com.example.agentfixture.CollectionCallSample;
import com.example.agentfixture.SynchronizedQueueCallSample;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AgentCollectionHooks;
import se.deversity.asynctest.AgentLockHooks;
import se.deversity.asynctest.AgentThreadHooks;

import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The weave table, and the receiver capture it exists to perform. */
class CollectionAccessWeaverTest {

    public static final ConcurrentLinkedQueue<Object> SEEN = new ConcurrentLinkedQueue<>();

    /** The monitors the synchronized-method variants were handed, in call order (#796). */
    public static final ConcurrentLinkedQueue<Object> MONITORS = new ConcurrentLinkedQueue<>();

    /**
     * Stands in for {@link AgentCollectionHooks} so the assertion is about capture, not recording.
     * One method per table entry: the weaver resolves the whole table against this class, which is
     * itself the check that the table and the hook signatures agree.
     */
    public static class StubHooks {
        public static Object mapPut(Map<Object, Object> receiver, Object key, Object value) {
            SEEN.add(receiver);
            return receiver.put(key, value);
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        public static Object enumMapPut(java.util.EnumMap receiver, Enum key, Object value) {
            SEEN.add(receiver);
            return receiver.put(key, value);
        }

        public static Object mapGet(Map<Object, Object> receiver, Object key) {
            SEEN.add(receiver);
            return receiver.get(key);
        }

        public static Object mapRemove(Map<Object, Object> receiver, Object key) {
            return receiver.remove(key);
        }

        public static boolean mapRemove(Map<Object, Object> receiver, Object key, Object value) {
            return receiver.remove(key, value);
        }

        public static void mapClear(Map<Object, Object> receiver) {
            receiver.clear();
        }

        public static boolean mapContainsKey(Map<Object, Object> receiver, Object key) {
            return receiver.containsKey(key);
        }

        public static int mapSize(Map<Object, Object> receiver) {
            return receiver.size();
        }

        public static boolean mapIsEmpty(Map<Object, Object> receiver) {
            return receiver.isEmpty();
        }

        public static java.util.Map.Entry<Object, Object> navigableFirstEntry(
                java.util.NavigableMap<Object, Object> receiver) {
            return receiver.firstEntry();
        }

        public static java.util.Map.Entry<Object, Object> navigableLastEntry(
                java.util.NavigableMap<Object, Object> receiver) {
            return receiver.lastEntry();
        }

        public static java.util.Map.Entry<Object, Object> navigableFloorEntry(
                java.util.NavigableMap<Object, Object> receiver, Object key) {
            return receiver.floorEntry(key);
        }

        public static java.util.Map.Entry<Object, Object> navigableCeilingEntry(
                java.util.NavigableMap<Object, Object> receiver, Object key) {
            return receiver.ceilingEntry(key);
        }

        public static java.util.Map.Entry<Object, Object> navigableLowerEntry(
                java.util.NavigableMap<Object, Object> receiver, Object key) {
            return receiver.lowerEntry(key);
        }

        public static java.util.Map.Entry<Object, Object> navigableHigherEntry(
                java.util.NavigableMap<Object, Object> receiver, Object key) {
            return receiver.higherEntry(key);
        }

        public static java.util.Map.Entry<Object, Object> navigablePollFirstEntry(
                java.util.NavigableMap<Object, Object> receiver) {
            return receiver.pollFirstEntry();
        }

        public static java.util.Map.Entry<Object, Object> navigablePollLastEntry(
                java.util.NavigableMap<Object, Object> receiver) {
            return receiver.pollLastEntry();
        }

        public static void bitSetSet(java.util.BitSet receiver, int bitIndex) {
            receiver.set(bitIndex);
        }

        public static void bitSetSet(java.util.BitSet receiver, int bitIndex, boolean value) {
            receiver.set(bitIndex, value);
        }

        public static void bitSetSet(java.util.BitSet receiver, int fromIndex, int toIndex) {
            receiver.set(fromIndex, toIndex);
        }

        public static void bitSetSet(java.util.BitSet receiver, int fromIndex, int toIndex, boolean value) {
            receiver.set(fromIndex, toIndex, value);
        }

        public static void bitSetClear(java.util.BitSet receiver, int bitIndex) {
            receiver.clear(bitIndex);
        }

        public static void bitSetClear(java.util.BitSet receiver, int fromIndex, int toIndex) {
            receiver.clear(fromIndex, toIndex);
        }

        public static void bitSetClear(java.util.BitSet receiver) {
            receiver.clear();
        }

        public static void bitSetFlip(java.util.BitSet receiver, int bitIndex) {
            receiver.flip(bitIndex);
        }

        public static void bitSetFlip(java.util.BitSet receiver, int fromIndex, int toIndex) {
            receiver.flip(fromIndex, toIndex);
        }

        public static void bitSetAnd(java.util.BitSet receiver, java.util.BitSet other) {
            receiver.and(other);
        }

        public static void bitSetOr(java.util.BitSet receiver, java.util.BitSet other) {
            receiver.or(other);
        }

        public static void bitSetXor(java.util.BitSet receiver, java.util.BitSet other) {
            receiver.xor(other);
        }

        public static void bitSetAndNot(java.util.BitSet receiver, java.util.BitSet other) {
            receiver.andNot(other);
        }

        public static boolean bitSetGet(java.util.BitSet receiver, int bitIndex) {
            return receiver.get(bitIndex);
        }

        public static java.util.BitSet bitSetGet(java.util.BitSet receiver, int fromIndex, int toIndex) {
            return receiver.get(fromIndex, toIndex);
        }

        public static int bitSetCardinality(java.util.BitSet receiver) {
            return receiver.cardinality();
        }

        public static int bitSetNextSetBit(java.util.BitSet receiver, int fromIndex) {
            return receiver.nextSetBit(fromIndex);
        }

        public static int bitSetNextClearBit(java.util.BitSet receiver, int fromIndex) {
            return receiver.nextClearBit(fromIndex);
        }

        public static int bitSetLength(java.util.BitSet receiver) {
            return receiver.length();
        }

        public static int bitSetPreviousSetBit(java.util.BitSet receiver, int fromIndex) {
            return receiver.previousSetBit(fromIndex);
        }

        public static int bitSetPreviousClearBit(java.util.BitSet receiver, int fromIndex) {
            return receiver.previousClearBit(fromIndex);
        }

        public static boolean bitSetIntersects(java.util.BitSet receiver, java.util.BitSet other) {
            return receiver.intersects(other);
        }

        public static int bitSetSize(java.util.BitSet receiver) {
            return receiver.size();
        }

        public static java.util.stream.IntStream bitSetStream(java.util.BitSet receiver) {
            return receiver.stream();
        }

        public static long[] bitSetToLongArray(java.util.BitSet receiver) {
            return receiver.toLongArray();
        }

        public static byte[] bitSetToByteArray(java.util.BitSet receiver) {
            return receiver.toByteArray();
        }

        public static boolean bitSetEquals(java.util.BitSet receiver, Object other) {
            return receiver.equals(other);
        }

        public static int bitSetHashCode(java.util.BitSet receiver) {
            return receiver.hashCode();
        }

        public static Object bitSetClone(java.util.BitSet receiver) {
            return receiver.clone();
        }

        public static boolean bitSetIsEmpty(java.util.BitSet receiver) {
            return receiver.isEmpty();
        }

        public static Object mapPutIfAbsent(Map<Object, Object> receiver, Object key, Object value) {
            return receiver.putIfAbsent(key, value);
        }

        public static Object mapReplace(Map<Object, Object> receiver, Object key, Object value) {
            return receiver.replace(key, value);
        }

        public static boolean mapReplace(Map<Object, Object> receiver, Object key, Object oldValue,
                                         Object newValue) {
            return receiver.replace(key, oldValue, newValue);
        }

        public static void mapPutAll(Map<Object, Object> receiver, Map<?, ?> entries) {
            receiver.putAll(entries);
        }

        public static String propertiesGetProperty(java.util.Properties receiver, String key) {
            return receiver.getProperty(key);
        }

        public static String propertiesGetProperty(java.util.Properties receiver, String key,
                                                   String defaultValue) {
            return receiver.getProperty(key, defaultValue);
        }

        public static Object propertiesSetProperty(java.util.Properties receiver, String key, String value) {
            return receiver.setProperty(key, value);
        }

        public static Object mapGetOrDefault(Map<Object, Object> receiver, Object key,
                                             Object defaultValue) {
            return receiver.getOrDefault(key, defaultValue);
        }

        public static void mapForEach(Map<Object, Object> receiver,
                                      java.util.function.BiConsumer<Object, Object> action) {
            receiver.forEach(action);
        }

        public static void iterableForEach(Iterable<Object> receiver,
                                           java.util.function.Consumer<Object> action) {
            receiver.forEach(action);
        }

        public static Object vectorElementAt(java.util.Vector<Object> receiver, int index) {
            return receiver.elementAt(index);
        }

        public static Object vectorFirstElement(java.util.Vector<Object> receiver) {
            return receiver.firstElement();
        }

        public static Object vectorLastElement(java.util.Vector<Object> receiver) {
            return receiver.lastElement();
        }

        public static Object stackPeek(java.util.Stack<Object> receiver) {
            return receiver.peek();
        }

        public static Object stackPop(java.util.Stack<Object> receiver) {
            return receiver.pop();
        }

        public static Object dequeGetFirst(java.util.Deque<Object> receiver) {
            return receiver.getFirst();
        }

        public static Object dequeGetLast(java.util.Deque<Object> receiver) {
            return receiver.getLast();
        }

        public static Object listGetFirst(java.util.List<Object> receiver) {
            return receiver.getFirst();
        }

        public static Object listGetLast(java.util.List<Object> receiver) {
            return receiver.getLast();
        }

        public static Object sortedSetFirst(java.util.SortedSet<Object> receiver) {
            return receiver.first();
        }

        public static Object sortedSetLast(java.util.SortedSet<Object> receiver) {
            return receiver.last();
        }

        public static Object navigableSetFloor(java.util.NavigableSet<Object> receiver, Object bound) {
            return receiver.floor(bound);
        }

        public static Object navigableSetCeiling(java.util.NavigableSet<Object> receiver, Object bound) {
            return receiver.ceiling(bound);
        }

        public static Object navigableSetLower(java.util.NavigableSet<Object> receiver, Object bound) {
            return receiver.lower(bound);
        }

        public static Object navigableSetHigher(java.util.NavigableSet<Object> receiver, Object bound) {
            return receiver.higher(bound);
        }

        public static Object navigableSetPollFirst(java.util.NavigableSet<Object> receiver) {
            return receiver.pollFirst();
        }

        public static Object navigableSetPollLast(java.util.NavigableSet<Object> receiver) {
            return receiver.pollLast();
        }

        public static Object stackPush(java.util.Stack<Object> receiver, Object element) {
            return receiver.push(element);
        }

        public static java.util.Iterator<Object> dequeDescendingIterator(java.util.Deque<Object> receiver) {
            return receiver.descendingIterator();
        }

        public static java.util.stream.Stream<Object> collectionParallelStream(
                java.util.Collection<Object> receiver) {
            return receiver.parallelStream();
        }

        public static java.util.ListIterator<Object> listListIterator(java.util.List<Object> receiver) {
            return receiver.listIterator();
        }

        public static java.util.ListIterator<Object> listListIterator(java.util.List<Object> receiver, int index) {
            return receiver.listIterator(index);
        }

        public static java.util.Enumeration<Object> concurrentMapElements(
                java.util.concurrent.ConcurrentHashMap<Object, Object> receiver) {
            return receiver.elements();
        }

        public static java.util.Enumeration<Object> hashtableElements(java.util.Hashtable<Object, Object> receiver) {
            return receiver.elements();
        }

        public static java.util.Enumeration<Object> concurrentMapKeys(
                java.util.concurrent.ConcurrentHashMap<Object, Object> receiver) {
            return receiver.keys();
        }

        public static java.util.Enumeration<Object> hashtableKeys(java.util.Hashtable<Object, Object> receiver) {
            return receiver.keys();
        }

        public static Object concurrentMapSearch(java.util.concurrent.ConcurrentHashMap<Object, Object> receiver,
                long parallelismThreshold, java.util.function.BiFunction<Object, Object, Object> searchFunction) {
            return receiver.search(parallelismThreshold, searchFunction);
        }

        public static Object concurrentMapReduceValues(java.util.concurrent.ConcurrentHashMap<Object, Object> receiver,
                long parallelismThreshold, java.util.function.BiFunction<Object, Object, Object> reducer) {
            return receiver.reduceValues(parallelismThreshold, reducer);
        }

        public static Object concurrentMapReduceValues(java.util.concurrent.ConcurrentHashMap<Object, Object> receiver,
                long parallelismThreshold, java.util.function.Function<Object, Object> transformer,
                java.util.function.BiFunction<Object, Object, Object> reducer) {
            return receiver.reduceValues(parallelismThreshold, transformer, reducer);
        }

        public static Object concurrentMapSearchValues(java.util.concurrent.ConcurrentHashMap<Object, Object> receiver,
                long parallelismThreshold, java.util.function.Function<Object, Object> searchFunction) {
            return receiver.searchValues(parallelismThreshold, searchFunction);
        }

        public static Object concurrentMapSearchKeys(java.util.concurrent.ConcurrentHashMap<Object, Object> receiver,
                long parallelismThreshold, java.util.function.Function<Object, Object> searchFunction) {
            return receiver.searchKeys(parallelismThreshold, searchFunction);
        }

        public static Object concurrentMapSearchEntries(java.util.concurrent.ConcurrentHashMap<Object, Object> receiver,
                long parallelismThreshold,
                java.util.function.Function<java.util.Map.Entry<Object, Object>, Object> searchFunction) {
            return receiver.searchEntries(parallelismThreshold, searchFunction);
        }

        public static Object concurrentMapReduce(java.util.concurrent.ConcurrentHashMap<Object, Object> receiver,
                long parallelismThreshold, java.util.function.BiFunction<Object, Object, Object> transformer,
                java.util.function.BiFunction<Object, Object, Object> reducer) {
            return receiver.reduce(parallelismThreshold, transformer, reducer);
        }

        public static Object concurrentMapReduceKeys(java.util.concurrent.ConcurrentHashMap<Object, Object> receiver,
                long parallelismThreshold, java.util.function.BiFunction<Object, Object, Object> reducer) {
            return receiver.reduceKeys(parallelismThreshold, reducer);
        }

        public static Object concurrentMapReduceKeys(java.util.concurrent.ConcurrentHashMap<Object, Object> receiver,
                long parallelismThreshold, java.util.function.Function<Object, Object> transformer,
                java.util.function.BiFunction<Object, Object, Object> reducer) {
            return receiver.reduceKeys(parallelismThreshold, transformer, reducer);
        }

        public static java.util.Map.Entry<Object, Object> concurrentMapReduceEntries(
                java.util.concurrent.ConcurrentHashMap<Object, Object> receiver, long parallelismThreshold,
                java.util.function.BiFunction<java.util.Map.Entry<Object, Object>, java.util.Map.Entry<Object, Object>,
                        ? extends java.util.Map.Entry<Object, Object>> reducer) {
            return receiver.reduceEntries(parallelismThreshold, reducer);
        }

        public static Object concurrentMapReduceEntries(java.util.concurrent.ConcurrentHashMap<Object, Object> receiver,
                long parallelismThreshold,
                java.util.function.Function<java.util.Map.Entry<Object, Object>, Object> transformer,
                java.util.function.BiFunction<Object, Object, Object> reducer) {
            return receiver.reduceEntries(parallelismThreshold, transformer, reducer);
        }

        public static Object[] collectionToArray(java.util.Collection<Object> receiver) {
            return receiver.toArray();
        }

        public static Object[] collectionToArray(java.util.Collection<Object> receiver, Object[] into) {
            return receiver.toArray(into);
        }

        public static Object[] collectionToArray(java.util.Collection<Object> receiver,
                                                 java.util.function.IntFunction<Object[]> generator) {
            return receiver.toArray(generator);
        }

        public static Object dequePeekFirst(java.util.Deque<Object> receiver) {
            return receiver.peekFirst();
        }

        public static Object dequePeekLast(java.util.Deque<Object> receiver) {
            return receiver.peekLast();
        }

        public static boolean queueIsEmpty(java.util.Queue<Object> receiver) {
            return receiver.isEmpty();
        }

        public static Object queueElement(java.util.Queue<Object> receiver) {
            return receiver.element();
        }

        public static Object mapCompute(Map<Object, Object> receiver, Object key,
                java.util.function.BiFunction<Object, Object, Object> remapping) {
            return receiver.compute(key, remapping);
        }

        public static Object mapComputeIfPresent(Map<Object, Object> receiver, Object key,
                java.util.function.BiFunction<Object, Object, Object> remapping) {
            return receiver.computeIfPresent(key, remapping);
        }

        public static Object mapComputeIfAbsent(Map<Object, Object> receiver, Object key,
                java.util.function.Function<Object, Object> mapping) {
            return receiver.computeIfAbsent(key, mapping);
        }

        public static Object mapMerge(Map<Object, Object> receiver, Object key, Object value,
                java.util.function.BiFunction<Object, Object, Object> remapping) {
            return receiver.merge(key, value, remapping);
        }

        public static java.util.Iterator<Object> iterableIterator(Iterable<Object> receiver) {
            return receiver.iterator();
        }

        public static java.util.stream.Stream<Object> collectionStream(
                java.util.Collection<Object> receiver) {
            return receiver.stream();
        }

        public static java.util.Set<Object> mapKeySet(Map<Object, Object> receiver) {
            return receiver.keySet();
        }

        public static java.util.Collection<Object> mapValues(Map<Object, Object> receiver) {
            return receiver.values();
        }

        public static java.util.Set<Map.Entry<Object, Object>> mapEntrySet(
                Map<Object, Object> receiver) {
            return receiver.entrySet();
        }

        public static boolean collectionAdd(java.util.Collection<Object> receiver, Object element) {
            return receiver.add(element);
        }

        public static boolean collectionRemove(java.util.Collection<Object> receiver, Object element) {
            return receiver.remove(element);
        }

        public static boolean collectionContains(java.util.Collection<Object> receiver, Object element) {
            return receiver.contains(element);
        }

        public static void collectionClear(java.util.Collection<Object> receiver) {
            receiver.clear();
        }

        public static Object listGet(List<Object> receiver, int index) {
            return receiver.get(index);
        }

        public static Object listSet(List<Object> receiver, int index, Object element) {
            return receiver.set(index, element);
        }

        public static void listAddAt(List<Object> receiver, int index, Object element) {
            receiver.add(index, element);
        }

        public static Object listRemoveAt(List<Object> receiver, int index) {
            return receiver.remove(index);
        }

        public static boolean queueOffer(Queue<Object> receiver, Object element) {
            return receiver.offer(element);
        }

        public static Object queuePoll(Queue<Object> receiver) {
            return receiver.poll();
        }

        public static Object queuePeek(Queue<Object> receiver) {
            return receiver.peek();
        }

        public static boolean collectionAddAll(java.util.Collection<Object> receiver,
                                               java.util.Collection<? extends Object> elements) {
            return receiver.addAll(elements);
        }

        public static boolean collectionRemoveIf(java.util.Collection<Object> receiver,
                                                 java.util.function.Predicate<? super Object> filter) {
            return receiver.removeIf(filter);
        }

        public static void listSort(java.util.List<Object> receiver, java.util.Comparator<? super Object> comparator) {
            receiver.sort(comparator);
        }

        public static void collectionsSort(java.util.List<Object> list) {
            list.sort(null);
        }

        public static void collectionsSort(java.util.List<Object> list, java.util.Comparator<? super Object> comparator) {
            list.sort(comparator);
        }

        public static void listReplaceAll(java.util.List<Object> receiver,
                                          java.util.function.UnaryOperator<Object> operator) {
            receiver.replaceAll(operator);
        }

        public static void mapReplaceAll(java.util.Map<Object, Object> receiver,
                                         java.util.function.BiFunction<? super Object, ? super Object, ?> function) {
            receiver.replaceAll(function);
        }

        public static Object queueRemove(Queue<Object> receiver) {
            return receiver.remove();
        }

        public static boolean dequeOfferFirst(java.util.Deque<Object> receiver, Object element) {
            return receiver.offerFirst(element);
        }

        public static boolean dequeOfferLast(java.util.Deque<Object> receiver, Object element) {
            return receiver.offerLast(element);
        }

        public static void dequeAddFirst(java.util.Deque<Object> receiver, Object element) {
            receiver.addFirst(element);
        }

        public static void dequeAddLast(java.util.Deque<Object> receiver, Object element) {
            receiver.addLast(element);
        }

        public static void dequePush(java.util.Deque<Object> receiver, Object element) {
            receiver.push(element);
        }

        public static Object dequePollFirst(java.util.Deque<Object> receiver) {
            return receiver.pollFirst();
        }

        public static Object dequePollLast(java.util.Deque<Object> receiver) {
            return receiver.pollLast();
        }

        public static Object dequeRemoveFirst(java.util.Deque<Object> receiver) {
            return receiver.removeFirst();
        }

        public static Object dequeRemoveLast(java.util.Deque<Object> receiver) {
            return receiver.removeLast();
        }

        public static Object dequePop(java.util.Deque<Object> receiver) {
            return receiver.pop();
        }

        public static void blockingDequePutFirst(java.util.concurrent.BlockingDeque<Object> receiver,
                                                 Object element) throws InterruptedException {
            receiver.putFirst(element);
        }

        public static void blockingDequePutLast(java.util.concurrent.BlockingDeque<Object> receiver,
                                                Object element) throws InterruptedException {
            receiver.putLast(element);
        }

        public static boolean blockingDequeOfferFirst(
                java.util.concurrent.BlockingDeque<Object> receiver, Object element, long timeout,
                java.util.concurrent.TimeUnit unit) throws InterruptedException {
            return receiver.offerFirst(element, timeout, unit);
        }

        public static boolean blockingDequeOfferLast(
                java.util.concurrent.BlockingDeque<Object> receiver, Object element, long timeout,
                java.util.concurrent.TimeUnit unit) throws InterruptedException {
            return receiver.offerLast(element, timeout, unit);
        }

        public static Object blockingDequeTakeFirst(java.util.concurrent.BlockingDeque<Object> receiver)
                throws InterruptedException {
            return receiver.takeFirst();
        }

        public static Object blockingDequeTakeLast(java.util.concurrent.BlockingDeque<Object> receiver)
                throws InterruptedException {
            return receiver.takeLast();
        }

        public static Object blockingDequePollFirst(
                java.util.concurrent.BlockingDeque<Object> receiver, long timeout,
                java.util.concurrent.TimeUnit unit) throws InterruptedException {
            return receiver.pollFirst(timeout, unit);
        }

        public static Object blockingDequePollLast(
                java.util.concurrent.BlockingDeque<Object> receiver, long timeout,
                java.util.concurrent.TimeUnit unit) throws InterruptedException {
            return receiver.pollLast(timeout, unit);
        }

        // The synchronized-method variants (#796): the same calls, plus the monitor the weaver
        // loaded, which is what the capture test below reads back.

        public static boolean collectionAdd(java.util.Collection<Object> receiver, Object element, Object monitor) {
            MONITORS.add(monitor);
            return receiver.add(element);
        }

        public static boolean collectionRemove(java.util.Collection<Object> receiver, Object element, Object monitor) {
            MONITORS.add(monitor);
            return receiver.remove(element);
        }

        public static boolean collectionAddAll(java.util.Collection<Object> receiver, java.util.Collection<? extends Object> elements, Object monitor) {
            MONITORS.add(monitor);
            return receiver.addAll(elements);
        }

        public static boolean queueOffer(Queue<Object> receiver, Object element, Object monitor) {
            MONITORS.add(monitor);
            return receiver.offer(element);
        }

        public static Object queuePoll(Queue<Object> receiver, Object monitor) {
            MONITORS.add(monitor);
            return receiver.poll();
        }

        public static Object queueRemove(Queue<Object> receiver, Object monitor) {
            MONITORS.add(monitor);
            return receiver.remove();
        }

        public static boolean dequeOfferFirst(java.util.Deque<Object> receiver, Object element, Object monitor) {
            MONITORS.add(monitor);
            return receiver.offerFirst(element);
        }

        public static boolean dequeOfferLast(java.util.Deque<Object> receiver, Object element, Object monitor) {
            MONITORS.add(monitor);
            return receiver.offerLast(element);
        }

        public static void dequeAddFirst(java.util.Deque<Object> receiver, Object element, Object monitor) {
            MONITORS.add(monitor);
            receiver.addFirst(element);
        }

        public static void dequeAddLast(java.util.Deque<Object> receiver, Object element, Object monitor) {
            MONITORS.add(monitor);
            receiver.addLast(element);
        }

        public static void dequePush(java.util.Deque<Object> receiver, Object element, Object monitor) {
            MONITORS.add(monitor);
            receiver.push(element);
        }

        public static Object dequePollFirst(java.util.Deque<Object> receiver, Object monitor) {
            MONITORS.add(monitor);
            return receiver.pollFirst();
        }

        public static Object dequePollLast(java.util.Deque<Object> receiver, Object monitor) {
            MONITORS.add(monitor);
            return receiver.pollLast();
        }

        public static Object dequeRemoveFirst(java.util.Deque<Object> receiver, Object monitor) {
            MONITORS.add(monitor);
            return receiver.removeFirst();
        }

        public static Object dequeRemoveLast(java.util.Deque<Object> receiver, Object monitor) {
            MONITORS.add(monitor);
            return receiver.removeLast();
        }

        public static Object dequePop(java.util.Deque<Object> receiver, Object monitor) {
            MONITORS.add(monitor);
            return receiver.pop();
        }
    }

    @Test
    @DisplayName("every table entry resolves to a hook with the matching erased signature")
    void tableAndHooksAgree() {
        List<AsmVisitorWrapper> substitutions =
                CollectionAccessWeaver.substitutions(AgentCollectionHooks.class);
        List<AsmVisitorWrapper> lockSubstitutions =
                CollectionAccessWeaver.lockSubstitutions(AgentLockHooks.class);
        List<AsmVisitorWrapper> threadSubstitutions =
                CollectionAccessWeaver.threadSubstitutions(AgentThreadHooks.class);

        assertEquals(AgentCollectionHooks.class.getName(), CollectionAccessWeaver.hooksClassName(),
                "the weaver names the hook class by string, because the agent module must not "
                        + "depend on the library. If these drift, weaving fails at install time "
                        + "with a ClassNotFoundException instead of here.");
        assertEquals(AgentLockHooks.class.getName(), CollectionAccessWeaver.lockHooksClassName(),
                "same contract for the lock hooks");
        assertEquals(AgentThreadHooks.class.getName(), CollectionAccessWeaver.threadHooksClassName(),
                "same contract for the thread hooks");
        // targets() throws IllegalStateException for an entry with no matching hook, so reaching
        // these lines is the assertion: every entry of both tables found its method. The whole
        // table travels in one visitor since the MemberSubstitution replacement.
        assertEquals(1, substitutions.size(), "one visitor carries the whole collection table");
        assertEquals(1, lockSubstitutions.size(), "one visitor carries the whole lock table");
        assertEquals(2, threadSubstitutions.size(),
                "one visitor carries the whole thread table, and one marks the threads a woven "
                        + "class constructs (#737)");
    }

    @Test
    @DisplayName("the receiver is captured through both an interface call and a concrete-type call")
    void capturesReceiverForBothCallShapes() throws Exception {
        SEEN.clear();
        Class<?> woven = new ByteBuddy()
                .redefine(CollectionCallSample.class)
                .visit(CollectionAccessWeaver.substitutions(StubHooks.class).get(0))
                .make()
                .load(getClass().getClassLoader(), ClassLoadingStrategy.Default.CHILD_FIRST)
                .getLoaded();

        Object sample = woven.getDeclaredConstructor().newInstance();
        woven.getMethod("store", String.class, String.class).invoke(sample, "k", "v");

        Object viaInterface = woven.getField("viaInterface").get(sample);
        Object viaConcreteType = woven.getField("viaConcreteType").get(sample);

        assertEquals(1, ((Map<?, ?>) viaInterface).size(), "the original interface call must still happen");
        assertEquals(1, ((Map<?, ?>) viaConcreteType).size(), "the original concrete call must still happen");
        assertEquals(2, SEEN.size(), "both call shapes must be observed");
        assertSame(viaInterface, SEEN.poll(), "first recorded object is the interface-typed receiver");
        assertSame(viaConcreteType, SEEN.poll(), "second recorded object is the concrete-typed receiver");
    }

    @Test
    @DisplayName("a queue offer or take hands its hook the enclosing method's own monitor")
    void passesTheSynchronizedMethodsMonitorToTheQueueHooks() throws Exception {
        MONITORS.clear();
        Class<?> woven = new ByteBuddy()
                .redefine(SynchronizedQueueCallSample.class)
                .visit(CollectionAccessWeaver.substitutions(StubHooks.class).get(0))
                .make()
                .load(getClass().getClassLoader(), ClassLoadingStrategy.Default.CHILD_FIRST)
                .getLoaded();
        Object sample = woven.getDeclaredConstructor().newInstance();
        Object element = new Object();

        assertSame(element, woven.getMethod("offerAndPollHoldingThis", Object.class)
                        .invoke(sample, element),
                "the original offer and poll must still happen");
        assertEquals(List.of(sample, sample), List.copyOf(MONITORS),
                "an instance synchronized method holds this, and both the offer and the poll must be "
                        + "handed it: nothing else tells a queue hook the monitor is held");

        MONITORS.clear();
        assertSame(element, woven.getMethod("pushAndPopHoldingTheClass", Object.class)
                        .invoke(null, element),
                "the original push and pop must still happen");
        assertEquals(List.of(woven, woven), List.copyOf(MONITORS),
                "a static synchronized method holds its class");

        MONITORS.clear();
        assertSame(element, woven.getMethod("offerAndPollHoldingNothing", Object.class)
                        .invoke(sample, element),
                "the original offer and poll must still happen");
        assertEquals(List.of(sample, sample), List.copyOf(MONITORS),
                "an instance method that is not synchronized still passes this, for the hook to ask "
                        + "whether a synchronized caller holds it (#751)");

        MONITORS.clear();
        assertSame(element, woven.getMethod("pushAndPopInAStaticMethod", Object.class)
                        .invoke(null, element),
                "the original push and pop must still happen");
        assertTrue(MONITORS.isEmpty(),
                "a static method that is not synchronized has no monitor of its own to pass");

        MONITORS.clear();
        woven.getDeclaredConstructor(Object.class).newInstance(element);
        assertTrue(MONITORS.isEmpty(),
                "a constructor must not hand this anywhere: before its super call it is not yet an "
                        + "object, and loading it for a hook would not verify");
    }

    @Test
    @DisplayName("a queue call where the frame in force dropped this still verifies once woven")
    void aQueueCallWhoseFrameDroppedThisVerifies() throws Exception {
        // javac keeps this in every frame of an instance method; a shrinker need not. Armeria's
        // shaded Guava (Splitter.splitToList) has a loop frame of locals=[TOP, TOP, ...], and the
        // ALOAD 0 the queue hook's monitor probe inserted there failed verification.
        for (boolean synchronizedMethod : new boolean[] {false, true}) {
            MONITORS.clear();
            String name = "com/example/agentfixture/FrameDropsThis" + (synchronizedMethod ? "Synchronized" : "");
            org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(0);
            cw.visit(org.objectweb.asm.Opcodes.V17, org.objectweb.asm.Opcodes.ACC_PUBLIC, name, null,
                    "java/lang/Object", null);
            org.objectweb.asm.MethodVisitor init = cw.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC,
                    "<init>", "()V", null, null);
            init.visitCode();
            init.visitVarInsn(org.objectweb.asm.Opcodes.ALOAD, 0);
            init.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>",
                    "()V", false);
            init.visitInsn(org.objectweb.asm.Opcodes.RETURN);
            init.visitMaxs(1, 1);
            init.visitEnd();
            int access = org.objectweb.asm.Opcodes.ACC_PUBLIC
                    | (synchronizedMethod ? org.objectweb.asm.Opcodes.ACC_SYNCHRONIZED : 0);
            org.objectweb.asm.MethodVisitor mv = cw.visitMethod(access, "offer",
                    "(Ljava/util/Queue;Ljava/lang/Object;)Z", null, null);
            mv.visitCode();
            mv.visitInsn(org.objectweb.asm.Opcodes.NOP);
            org.objectweb.asm.Label dropped = new org.objectweb.asm.Label();
            mv.visitLabel(dropped);
            mv.visitFrame(org.objectweb.asm.Opcodes.F_FULL, 3,
                    new Object[] {org.objectweb.asm.Opcodes.TOP, "java/util/Queue", "java/lang/Object"},
                    0, new Object[0]);
            mv.visitVarInsn(org.objectweb.asm.Opcodes.ALOAD, 1);
            mv.visitVarInsn(org.objectweb.asm.Opcodes.ALOAD, 2);
            mv.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKEINTERFACE, "java/util/Queue", "offer",
                    "(Ljava/lang/Object;)Z", true);
            mv.visitInsn(org.objectweb.asm.Opcodes.IRETURN);
            mv.visitMaxs(2, 3);
            mv.visitEnd();
            cw.visitEnd();
            byte[] bytes = cw.toByteArray();
            String binary = name.replace('/', '.');
            net.bytebuddy.dynamic.ClassFileLocator locator = new net.bytebuddy.dynamic.ClassFileLocator.Compound(
                    net.bytebuddy.dynamic.ClassFileLocator.Simple.of(binary, bytes),
                    net.bytebuddy.dynamic.ClassFileLocator.ForClassLoader.ofSystemLoader());
            Class<?> woven = new ByteBuddy()
                    .redefine(net.bytebuddy.pool.TypePool.Default.of(locator).describe(binary).resolve(), locator)
                    .visit(CollectionAccessWeaver.substitutions(StubHooks.class).get(0))
                    .make()
                    .load(getClass().getClassLoader(), ClassLoadingStrategy.Default.CHILD_FIRST)
                    .getLoaded();
            Queue<Object> queue = new ConcurrentLinkedQueue<>();
            Object element = new Object();

            // Running the method verifies it: a VerifyError here is the defect.
            assertEquals(Boolean.TRUE, woven.getMethod("offer", Queue.class, Object.class)
                    .invoke(woven.getDeclaredConstructor().newInstance(), queue, element));
            assertSame(element, queue.poll(), "the original offer must still happen");
            assertTrue(MONITORS.isEmpty(), "with this out of the frame there is no monitor to hand over");
        }
    }
}
