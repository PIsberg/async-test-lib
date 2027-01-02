package com.example.agentfixture;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Hashtable;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/** Containers whose owner hands out a copy made with a constructor or {@code copyOf}, the usual way to take a snapshot. */
public class CollectionCopyBean {

    /** What is kept in the containers. */
    public static class Item {
        public int uses;
    }

    /** A list that copies what it is given in its own constructor. */
    public static class Snapshot extends ArrayList<Item> {
        private static final long serialVersionUID = 1L;

        public Snapshot(Collection<Item> items) {
            super(items);
        }
    }

    private final Queue<Item> queue = new ConcurrentLinkedQueue<>();
    private final List<Item> onWrite = new CopyOnWriteArrayList<>();
    private final Map<String, Item> concurrent = new ConcurrentHashMap<>();

    private final List<Item> list = new ArrayList<>();
    private final Map<String, Item> map = new HashMap<>();

    // What a reference names is called from a class the JVM makes, which nobody can weave (#2376).
    private static final Function<Collection<Item>, List<Item>> TO_LIST = ArrayList::new;
    private static final Function<Collection<Item>, List<Item>> TO_IMMUTABLE = List::copyOf;
    private static final Function<Map<String, Item>, Map<String, Item>> TO_MAP = HashMap::new;

    public int copyTheListByReference() {
        return TO_LIST.apply(list).size();
    }

    public int copyTheListByCopyOfReference() {
        return TO_IMMUTABLE.apply(list).size();
    }

    public int copyTheMapByReference() {
        return TO_MAP.apply(map).size();
    }

    public synchronized int copyTheListByReferenceUnderTheLock() {
        return TO_LIST.apply(list).size();
    }

    public int useACopyOfTheQueueByReference() {
        Item item = TO_LIST.apply(queue).get(0);
        return ++item.uses;
    }

    private final List<Item> syncList = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, Item> syncMap = Collections.synchronizedMap(new HashMap<>());
    private final Map<String, Item> table = new Hashtable<>();

    /** Puts a new item into the collections that lock each call by themselves. */
    public void storeInTheWrappers() {
        Item item = new Item();
        syncList.add(item);
        syncMap.put("only", item);
        table.put("only", item);
    }

    // Each of these walks the wrapper's iterator, which takes no lock (#2378).

    public int mapOfTheWrapper() {
        return new HashMap<>(syncMap).size();
    }

    public int putAllOfTheWrapper() {
        Map<String, Item> copy = new TreeMap<>();
        copy.putAll(syncMap);
        return copy.size();
    }

    public int mapOfTheTable() {
        return new ConcurrentHashMap<>(table).size();
    }

    public int setOfTheWrapper() {
        return new HashSet<>(syncList).size();
    }

    public int immutableSetOfTheWrapper() {
        return Set.copyOf(syncList).size();
    }

    public int addAllOfTheWrapper() {
        Set<Item> copy = new HashSet<>();
        copy.addAll(syncList);
        return copy.size();
    }

    // None of these does: toArray and forEach are made under the wrapper's lock, or the code holds it.

    public int listOfTheWrapper() {
        return new ArrayList<>(syncList).size();
    }

    public int immutableListOfTheWrapper() {
        return List.copyOf(syncList).size();
    }

    public int dequeOfTheWrapper() {
        return new ArrayDeque<>(syncList).size();
    }

    public int listOfItsValues() {
        return new ArrayList<>(syncMap.values()).size();
    }

    public int immutableMapOfTheWrapper() {
        return Map.copyOf(syncMap).size();
    }

    public int mapOfTheWrapperUnderItsLock() {
        synchronized (syncMap) {
            return new HashMap<>(syncMap).size();
        }
    }

    public int setOfTheWrapperUnderItsLock() {
        synchronized (syncList) {
            return new HashSet<>(syncList).size();
        }
    }

    public int mapOfTheTableUnderItsLock() {
        synchronized (table) {
            return new HashMap<>(table).size();
        }
    }

    /** Uses a new item, then puts it into every concurrent container. */
    public void publish() {
        Item item = new Item();
        item.uses++;
        queue.add(item);
        onWrite.add(item);
        concurrent.put("only", item);
    }

    /** Uses a new item, then puts it into the plain list and the plain map under this bean's monitor. */
    public void store() {
        Item item = new Item();
        item.uses++;
        synchronized (this) {
            list.add(item);
            map.put("only", item);
        }
    }

    public int useACopyOfTheQueue() {
        return ++new ArrayList<>(queue).get(0).uses;
    }

    public int useADequeMadeOfTheList() {
        return ++new ArrayDeque<>(onWrite).getFirst().uses;
    }

    public int useAnImmutableCopyOfTheList() {
        return ++List.copyOf(onWrite).get(0).uses;
    }

    public int useASetMadeOfTheValues() {
        return ++Set.copyOf(concurrent.values()).iterator().next().uses;
    }

    public int useACopyOfTheMap() {
        return ++new TreeMap<>(concurrent).firstEntry().getValue().uses;
    }

    public int useAnImmutableCopyOfTheMap() {
        return ++Map.copyOf(concurrent).get("only").uses;
    }

    /** A copy of a copy, each made in the arguments of the next. */
    public int useANestedCopy() {
        return ++new ArrayList<>(new HashSet<>(Collections.unmodifiableList(new ArrayList<>(queue)))).get(0).uses;
    }

    /** {@return the uses} The copy is made under the lock, the item is used after it. */
    public int useACopyMadeUnderTheLock() {
        List<Item> copy;
        synchronized (this) {
            copy = new ArrayList<>(list);
        }
        return ++copy.get(0).uses;
    }

    /** {@return the uses} The values of a plain map, copied under the lock. */
    public int useACopyOfTheValuesMadeUnderTheLock() {
        List<Item> copy;
        synchronized (this) {
            copy = new ArrayList<>(map.values());
        }
        return ++copy.get(0).uses;
    }

    /** {@return the uses} Broken: the copy is made under no lock. */
    public int useACopyMadeWithoutTheLock() {
        return ++new ArrayList<>(list).get(0).uses;
    }

    public int copyTheList() {
        return new ArrayList<>(list).size();
    }

    public int copyTheListWithCopyOf() {
        return List.copyOf(list).size();
    }

    public int copyTheListIntoASubclass() {
        return new Snapshot(list).size();
    }

    public int addTheListToAnother() {
        List<Item> copy = new ArrayList<>();
        copy.addAll(list);
        return copy.size();
    }

    public int copyTheMap() {
        return new HashMap<>(map).size();
    }

    public int putTheMapIntoAnother() {
        Map<String, Item> copy = new HashMap<>();
        copy.putAll(map);
        return copy.size();
    }

    public int copyTheListUnderTheLock() {
        synchronized (this) {
            return new ArrayList<>(list).size();
        }
    }

    public int copyTheMapUnderTheLock() {
        synchronized (this) {
            return Map.copyOf(map).size();
        }
    }
}
