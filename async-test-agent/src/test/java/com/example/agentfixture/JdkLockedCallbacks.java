package com.example.agentfixture;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Hashtable;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Vector;

/** Plain counters that only change inside a call the JDK makes under a lock of its own, and two that do not. */
public final class JdkLockedCallbacks {

    /** One counter per shape, so a finding names the shape. */
    public static final class Counters {
        private int inSyncMap;
        private int inHashtable;
        private int inSyncList;
        private int inVector;
        private int inNestedCall;
        private int inSort;
        private int inStaticSort;
        private int inReplaceAll;
        private int inMapReplaceAll;
        private int inTwoMaps;
        private int inConcurrentWalk;
    }

    /** The usual LRU cache: it counts what it evicts. */
    public static final class Lru extends LinkedHashMap<Integer, Integer> {
        private static final long serialVersionUID = 1L;
        private int evictions;

        @Override
        protected boolean removeEldestEntry(Map.Entry<Integer, Integer> eldest) {
            if (size() > 8) {
                evictions++;
                return true;
            }
            return false;
        }
    }

    /** Counts the bytes it gave out. */
    public static class Source extends InputStream {
        private int bufferedPosition;

        @Override
        public int read() {
            bufferedPosition++;
            return 'x';
        }
    }

    /** The same, read by every thread directly. */
    public static final class RacedSource extends InputStream {
        private int racedPosition;

        @Override
        public int read() {
            racedPosition++;
            return 'x';
        }
    }

    private final Map<Integer, Integer> lru = Collections.synchronizedMap(new Lru());
    private final Counters counters = new Counters();
    private final Map<String, Counters> syncMap = Collections.synchronizedMap(new HashMap<>(Map.of("a", counters)));
    private final Map<String, Counters> otherMap = Collections.synchronizedMap(new HashMap<>(Map.of("a", counters)));
    private final Hashtable<String, Counters> table = new Hashtable<>(Map.of("a", counters));
    private final List<Counters> syncList = Collections.synchronizedList(new ArrayList<>(List.of(counters)));
    private final List<Integer> sorted = Collections.synchronizedList(new ArrayList<>(List.of(3, 1, 2)));
    private final List<Integer> one = Collections.singletonList(1);
    private final List<Integer> shared = new ArrayList<>(List.of(3, 1, 2));
    private final Vector<Counters> vector = new Vector<>(List.of(counters));
    private final java.util.concurrent.ConcurrentHashMap<String, Counters> concurrent =
            new java.util.concurrent.ConcurrentHashMap<>(Map.of("a", counters));
    private final InputStream buffered = new BufferedInputStream(new Source(), 2);
    private final InputStream raced = new RacedSource();

    public void evict(int seed) {
        for (int i = 0; i < 20; i++) {
            lru.put(seed * 20 + i, i);
        }
    }

    public void computeInSyncMap() {
        syncMap.compute("a", (key, value) -> {
            value.inSyncMap++;
            return value;
        });
    }

    public void computeInHashtable() {
        table.compute("a", (key, value) -> {
            value.inHashtable++;
            return value;
        });
    }

    public void walkSyncList() {
        syncList.forEach(value -> value.inSyncList++);
    }

    /** Copies the list, which the wrapper does under its lock. */
    public int copySyncList() {
        return syncList.toArray().length + syncList.toArray(new Counters[0]).length
                + syncList.toArray(Counters[]::new).length;
    }

    public void walkVector() {
        vector.forEach(value -> value.inVector++);
    }

    /** Compares, and so counts, under the wrapper's lock. */
    public void sortSyncList() {
        sorted.sort((left, right) -> {
            counters.inSort++;
            return left.compareTo(right);
        });
    }

    /** The same through the older entry point. */
    public void sortSyncListStatically() {
        Collections.sort(sorted, (left, right) -> {
            counters.inStaticSort++;
            return left.compareTo(right);
        });
    }

    /** What the JDK gives everybody: these calls change nothing. */
    public void rewriteEmptyOnes() {
        Collections.<Integer>emptyList().sort(null);
        Collections.sort(Collections.<Integer>emptyList());
        Collections.<Integer>emptyList().replaceAll(value -> value);
        Collections.<Integer, Integer>emptyMap().replaceAll((key, value) -> value);
        one.sort(null);
    }

    /** Sorts a plain list with no lock. */
    public void sortSharedList() {
        try {
            shared.sort(null);
        } catch (java.util.ConcurrentModificationException e) { // NOPMD - what the race does, now and then
        }
    }

    public void replaceAllInVector() {
        vector.replaceAll(value -> {
            value.inReplaceAll++;
            return value;
        });
    }

    public void replaceAllInHashtable() {
        table.replaceAll((key, value) -> {
            value.inMapReplaceAll++;
            return value;
        });
    }

    /** Calls another synchronized map inside the function, and counts after that call returned. */
    public void computeAfterANestedCall() {
        syncMap.compute("a", (key, value) -> {
            otherMap.get("b");
            value.inNestedCall++;
            return value;
        });
    }

    /** Two maps have two locks: the counter has none in common. */
    public void computeInTwoMaps(boolean first) {
        for (int i = 0; i < 10; i++) {
            (first ? syncMap : otherMap).compute("a", (key, value) -> {
                value.inTwoMaps++;
                return value;
            });
        }
    }

    /** A walk of a {@code ConcurrentHashMap} holds nothing. */
    public void walkConcurrentMap() {
        for (int i = 0; i < 10; i++) {
            concurrent.forEach((key, value) -> value.inConcurrentWalk++);
        }
    }

    public void readBuffered() throws IOException {
        for (int i = 0; i < 6; i++) {
            buffered.read();
        }
    }

    public void readRaced() throws IOException {
        for (int i = 0; i < 6; i++) {
            raced.read();
        }
    }
}
