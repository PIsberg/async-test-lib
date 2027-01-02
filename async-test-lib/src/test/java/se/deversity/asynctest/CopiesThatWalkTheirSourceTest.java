package se.deversity.asynctest;

import java.util.AbstractCollection;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Hashtable;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.Vector;
import java.util.WeakHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.LinkedTransferQueue;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Which copies walk their source's iterator, asked of the JDK this runs on (#2378). A synchronized wrapper locks its
 * {@code toArray} and its {@code forEach} and not its iterator, so {@code new HashSet<>(syncList)} throws
 * {@code ConcurrentModificationException} beside an {@code add} and {@code new ArrayList<>(syncList)} does not.
 * {@code AgentCopyHooks.walksItsSource} has to know which is which, and a JDK release may change it.
 */
class CopiesThatWalkTheirSourceTest {

    private int walks;

    /** A collection of one element that counts the walks of its iterator, and answers the rest without one. */
    private final class Counting extends AbstractCollection<Object> {
        private final Object element;

        Counting(Object element) {
            this.element = element;
        }

        @Override
        public Iterator<Object> iterator() {
            walks++;
            return List.of(element).iterator();
        }

        @Override
        public int size() {
            return 1;
        }

        @Override
        public Object[] toArray() {
            return new Object[] {element};
        }

        @Override
        public void forEach(Consumer<? super Object> action) {
            action.accept(element);
        }
    }

    /** The same for a map: the walks of its entries. */
    private final class CountingMap extends AbstractMap<Object, Object> {
        @Override
        public Set<Entry<Object, Object>> entrySet() {
            return new AbstractSet<>() {
                @Override
                public Iterator<Entry<Object, Object>> iterator() {
                    walks++;
                    return Map.<Object, Object>of("k", "v").entrySet().iterator();
                }

                @Override
                public int size() {
                    return 1;
                }

                @Override
                public Object[] toArray() {
                    return Map.of("k", "v").entrySet().toArray();
                }

                @Override
                public <T> T[] toArray(T[] into) {
                    return Map.of("k", "v").entrySet().toArray(into);
                }
            };
        }
    }

    private void compare(String name, Object copy, boolean constructed, List<String> wrong) {
        boolean walked = walks > 0;
        walks = 0;
        if (AgentCopyHooks.walksItsSource(copy, constructed) != walked) {
            wrong.add(name + (walked ? " walks its source" : " does not walk its source"));
        }
    }

    @Test
    @DisplayName("the copies of a collection that walk it are the ones the JDK makes so")
    void copiesOfACollection() {
        Map<String, Function<Collection<Object>, Object>> copies = new LinkedHashMap<>();
        copies.put("new ArrayList", ArrayList::new);
        copies.put("new LinkedList", LinkedList::new);
        copies.put("new Vector", Vector::new);
        copies.put("new ArrayDeque", ArrayDeque::new);
        copies.put("new PriorityQueue", PriorityQueue::new);
        copies.put("new HashSet", HashSet::new);
        copies.put("new LinkedHashSet", LinkedHashSet::new);
        copies.put("new TreeSet", source -> new TreeSet<>(source));
        copies.put("new CopyOnWriteArrayList", source -> new CopyOnWriteArrayList<>(source));
        copies.put("new CopyOnWriteArraySet", CopyOnWriteArraySet::new);
        copies.put("new ConcurrentSkipListSet", source -> new ConcurrentSkipListSet<>(source));
        copies.put("new ConcurrentLinkedQueue", ConcurrentLinkedQueue::new);
        copies.put("new ConcurrentLinkedDeque", ConcurrentLinkedDeque::new);
        copies.put("new LinkedBlockingQueue", source -> new LinkedBlockingQueue<>(source));
        copies.put("new LinkedBlockingDeque", source -> new LinkedBlockingDeque<>(source));
        copies.put("new LinkedTransferQueue", LinkedTransferQueue::new);
        copies.put("new PriorityBlockingQueue", source -> new PriorityBlockingQueue<>(source));
        copies.put("List.copyOf", List::copyOf);
        copies.put("Set.copyOf", Set::copyOf);

        List<String> wrong = new ArrayList<>();
        copies.forEach((name, copy) -> compare(name, copy.apply(new Counting("one")), true, wrong));
        compare("EnumSet.copyOf", enumSetOf(new Counting(TimeUnit.DAYS)), true, wrong);
        assertEquals(List.of(), wrong);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static EnumSet<TimeUnit> enumSetOf(Collection source) {
        return EnumSet.copyOf((Collection<TimeUnit>) source);
    }

    @Test
    @DisplayName("so are the collections whose addAll does")
    void addAll() {
        List<Supplier<Collection<Object>>> receivers = List.of(ArrayList::new, LinkedList::new, Vector::new, ArrayDeque::new,
                PriorityQueue::new, HashSet::new, LinkedHashSet::new, TreeSet::new, CopyOnWriteArrayList::new,
                CopyOnWriteArraySet::new, ConcurrentSkipListSet::new, ConcurrentLinkedQueue::new, ConcurrentLinkedDeque::new,
                LinkedBlockingQueue::new, LinkedBlockingDeque::new, LinkedTransferQueue::new, PriorityBlockingQueue::new,
                () -> new ArrayBlockingQueue<>(2), () -> ConcurrentHashMap.newKeySet());
        List<String> wrong = new ArrayList<>();
        for (Supplier<Collection<Object>> each : receivers) {
            Collection<Object> receiver = each.get();
            receiver.addAll(new Counting("one"));
            compare(receiver.getClass().getSimpleName() + ".addAll", receiver, false, wrong);
        }
        assertEquals(List.of(), wrong);
    }

    @Test
    @DisplayName("a map is filled by a walk, by its constructor and by putAll, and Map.copyOf is not")
    void copiesOfAMap() {
        Map<String, Function<Map<Object, Object>, Object>> copies = new LinkedHashMap<>();
        copies.put("new HashMap", HashMap::new);
        copies.put("new LinkedHashMap", LinkedHashMap::new);
        copies.put("new TreeMap", source -> new TreeMap<>(source));
        copies.put("new WeakHashMap", WeakHashMap::new);
        copies.put("new IdentityHashMap", IdentityHashMap::new);
        copies.put("new Hashtable", Hashtable::new);
        copies.put("new ConcurrentHashMap", ConcurrentHashMap::new);
        copies.put("new ConcurrentSkipListMap", source -> new ConcurrentSkipListMap<>(source));
        copies.put("Map.copyOf", Map::copyOf);
        List<String> wrong = new ArrayList<>();
        copies.forEach((name, copy) -> compare(name, copy.apply(new CountingMap()), true, wrong));

        List<Supplier<Map<Object, Object>>> receivers = List.of(HashMap::new, LinkedHashMap::new, TreeMap::new, WeakHashMap::new,
                IdentityHashMap::new, Hashtable::new, Properties::new, ConcurrentHashMap::new, ConcurrentSkipListMap::new);
        for (Supplier<Map<Object, Object>> each : receivers) {
            Map<Object, Object> receiver = each.get();
            receiver.putAll(new CountingMap());
            compare(receiver.getClass().getSimpleName() + ".putAll", receiver, false, wrong);
        }
        assertEquals(List.of(), wrong);
    }
}
