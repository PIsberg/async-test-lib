package se.deversity.asynctest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.RaceConditionDetector;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Hashtable;
import java.util.Iterator;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A collection hook answers as the call it replaced where the program passes a null, or has a
 * collection of its own that answers one.
 *
 * <p>A hook wraps what it is given and what it gets back, so that each element is received as it is
 * reached. A wrapper around nothing would turn the program's own {@code NullPointerException} into
 * another one, later and inside the library, or make one up where the program had none.
 */
class AgentCollectionHooksOddCallsTest {

    private static final class Box {
        int value;
    }

    @Test
    @DisplayName("a null function is refused by the collection, whether the hook would have wrapped it or not")
    void aNullFunctionIsRefusedByTheCollection() {
        for (Map<Object, Object> map : List.<Map<Object, Object>>of(new HashMap<>(), new ConcurrentHashMap<>())) {
            String type = map.getClass().getSimpleName();
            assertThrows(NullPointerException.class, () -> AgentCollectionHooks.mapForEach(map, null), type);
            assertThrows(NullPointerException.class, () -> AgentCollectionHooks.mapReplaceAll(map, null), type);
        }
        for (List<Object> list : List.<List<Object>>of(new ArrayList<>(), new CopyOnWriteArrayList<>())) {
            String type = list.getClass().getSimpleName();
            assertThrows(NullPointerException.class, () -> AgentCollectionHooks.listReplaceAll(list, null), type);
            assertThrows(NullPointerException.class, () -> AgentCollectionHooks.collectionRemoveIf(list, null), type);
        }
    }

    /** Answers null where no collection may. */
    private static final class HollowList extends CopyOnWriteArrayList<Object> {
        private static final long serialVersionUID = 1L;

        @Override
        public Iterator<Object> iterator() {
            return null;
        }

        @Override
        public ListIterator<Object> listIterator() {
            return null;
        }

        @Override
        public ListIterator<Object> listIterator(int index) {
            return null;
        }

        @Override
        public Stream<Object> stream() {
            return null;
        }

        @Override
        public Stream<Object> parallelStream() {
            return null;
        }

        @Override
        public Object[] toArray() {
            return null;
        }

        @Override
        public <T> T[] toArray(T[] into) {
            return null;
        }
    }

    private static final class HollowDeque extends ArrayDeque<Object> {
        private static final long serialVersionUID = 1L;

        @Override
        public Iterator<Object> descendingIterator() {
            return null;
        }
    }

    private static final class HollowTable extends Hashtable<Object, Object> {
        private static final long serialVersionUID = 1L;

        @Override
        public Enumeration<Object> elements() {
            return null;
        }

        @Override
        public Enumeration<Object> keys() {
            return null;
        }
    }

    @Test
    @DisplayName("a collection that answers null is not wrapped: the caller gets its null")
    void aNullAnswerIsPassedOn() {
        List<Object> list = new HollowList();
        assertAll(
                () -> assertNull(AgentCollectionHooks.iterableIterator(list), "iterator()"),
                () -> assertNull(AgentCollectionHooks.listListIterator(list), "listIterator()"),
                () -> assertNull(AgentCollectionHooks.listListIterator(list, 0), "listIterator(int)"),
                () -> assertNull(AgentCollectionHooks.collectionStream(list), "stream()"),
                () -> assertNull(AgentCollectionHooks.collectionParallelStream(list), "parallelStream()"),
                () -> assertNull(AgentCollectionHooks.collectionToArray(list), "toArray()"),
                () -> assertNull(AgentCollectionHooks.collectionToArray(list, new Object[0]), "toArray(T[])"),
                () -> assertNull(AgentCollectionHooks.collectionToArray(list, Object[]::new), "toArray(IntFunction)"),
                () -> assertNull(AgentCollectionHooks.dequeDescendingIterator(new HollowDeque()), "descendingIterator()"),
                () -> assertNull(AgentCollectionHooks.hashtableElements(new HollowTable()), "elements()"),
                () -> assertNull(AgentCollectionHooks.hashtableKeys(new HollowTable()), "keys()"));
    }

    /** As the entry of a map whose mapping is gone may behave, by {@code Map.Entry}'s contract. */
    private static final class GoneEntry implements Map.Entry<Object, Object> {
        @Override
        public Object getKey() {
            throw new IllegalStateException("removed");
        }

        @Override
        public Object getValue() {
            throw new IllegalStateException("removed");
        }

        @Override
        public Object setValue(Object value) {
            throw new IllegalStateException("removed");
        }
    }

    @Test
    @DisplayName("an entry that left its map is handed out all the same")
    void anEntryThatLeftItsMapIsHandedOut() {
        Object gone = new GoneEntry();
        assertSame(gone, AgentCollectionHooks.iterableIterator(new LinkedBlockingQueue<>(List.of(gone))).next(),
                "the walk reads nothing of it that the program did not ask for");
    }

    @Test
    @DisplayName("what the caller left in the array it gave toArray is not taken for an element")
    void whatWasLeftInTheArrayIsNotReceived() throws InterruptedException {
        for (boolean queued : List.of(true, false)) {
            RaceConditionDetector detector = new RaceConditionDetector();
            Box box = new Box();
            BlockingQueue<Object> queue = new ArrayBlockingQueue<>(3);
            Thread producer = new Thread(() -> {
                AgentConcurrencyUtilHooks.offer(queue, "first"); // whoever takes this comes after nothing below
                box.value = 1;
                detector.recordFieldWrite(box, "value");
                if (queued) {
                    AgentConcurrencyUtilHooks.offer(queue, box);
                } else {
                    HappensBefore.release(box); // published to whoever receives it, and never put in this queue
                }
            });
            producer.start();
            producer.join();
            Thread consumer = new Thread(() -> {
                Object[] into = {"old", "old", box, "old"};
                Object[] filled = AgentCollectionHooks.collectionToArray(queue, into);
                assertSame(into, filled);
                detector.recordFieldRead(box, "value");
                box.value++;
                detector.recordFieldWrite(box, "value");
            });
            consumer.start();
            consumer.join();
            assertEquals(2, box.value, "the consumer ran to its end");
            assertEquals(!queued, detector.analyzeRaceConditions().hasIssues(),
                    queued ? "the box came out of the queue, after its producer" : "the box stood behind the null that ends the elements");
        }
    }

    @Test
    @DisplayName("getOrDefault gives back the default for an absent key and the mapped value for a present one")
    void getOrDefaultTellsAMissFromAHit() {
        for (Map<Object, Object> map : List.<Map<Object, Object>>of(new HashMap<>(), new ConcurrentHashMap<>())) {
            Object none = new Object();
            assertSame(none, AgentCollectionHooks.mapGetOrDefault(map, "k", none), "absent");
            map.put("k", "v");
            assertEquals("v", AgentCollectionHooks.mapGetOrDefault(map, "k", none), "present");
        }
    }

    @Test
    @DisplayName("an enumeration of a concurrent map ends where the map does")
    void anEnumerationEnds() {
        ConcurrentHashMap<Object, Object> map = new ConcurrentHashMap<>(Map.of("k", "v"));
        Enumeration<Object> values = AgentCollectionHooks.concurrentMapElements(map);
        assertTrue(values.hasMoreElements());
        assertEquals("v", values.nextElement());
        assertFalse(values.hasMoreElements());
    }
}
