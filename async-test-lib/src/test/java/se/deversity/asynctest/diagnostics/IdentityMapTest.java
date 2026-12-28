package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link IdentityMap} is a map in every respect but one: it never asks a key who it is (#2295). */
class IdentityMapTest {

    /** Two of these are equal, and are two factories. */
    private record Named(String prefix) implements ThreadFactory {
        @Override
        public Thread newThread(Runnable work) {
            return new Thread(work, prefix);
        }
    }

    /** Is not to be asked. */
    private static final class Shy {
        @Override
        public int hashCode() {
            throw new IllegalStateException("asked for a hash");
        }

        @Override
        public boolean equals(Object other) {
            throw new IllegalStateException("asked whether it equals another");
        }
    }

    @Test
    @DisplayName("two equal keys are two, and one that must not be asked is not")
    void keysAreToldApartByReference() {
        ThreadFactory one = new Named("worker");
        ThreadFactory other = new Named("worker");
        assertEquals(one, other);
        for (Map<ThreadFactory, Integer> map : List.<Map<ThreadFactory, Integer>>of(new IdentityMap<>(), IdentityMap.inOrder())) {
            assertNull(map.put(one, 1));
            assertNull(map.putIfAbsent(other, 2));
            assertEquals(2, map.size());
            assertEquals(1, map.get(one));
            assertEquals(2, map.get(other));
            assertFalse(map.containsKey(new Named("worker")));
        }
        Map<Shy, String> shy = new IdentityMap<>();
        Shy key = new Shy();
        assertNull(shy.put(key, "a"));
        assertEquals("a", shy.putIfAbsent(key, "b"));
        assertEquals("a", shy.computeIfAbsent(key, same -> "c"));
        assertEquals("ad", shy.merge(key, "d", String::concat));
        assertEquals("ade", shy.computeIfPresent(key, (same, now) -> now + "e"));
        assertEquals("adef", shy.compute(key, (same, now) -> now + "f"));
        assertEquals("adef", shy.getOrDefault(key, "none"));
        assertEquals("none", shy.getOrDefault(new Shy(), "none"));
        assertNull(shy.computeIfPresent(new Shy(), (same, now) -> now));
        assertFalse(shy.remove(key, "other"));
        assertTrue(shy.remove(key, "adef"));
        assertNull(shy.remove(key));
        assertTrue(shy.isEmpty());
    }

    @Test
    @DisplayName("the functions are given the key itself")
    void functionsAreGivenTheKey() {
        Map<Shy, Shy> map = new IdentityMap<>();
        Shy key = new Shy();
        assertSame(key, map.computeIfAbsent(key, same -> same));
        map.compute(key, (same, now) -> {
            assertSame(key, same);
            return now;
        });
        map.computeIfPresent(key, (same, now) -> {
            assertSame(key, same);
            return null;
        });
        assertTrue(map.isEmpty());
    }

    @Test
    @DisplayName("its views are live, can be walked while another thread writes, and remove what the walk is at")
    void viewsAreLive() {
        Map<Shy, Integer> map = new IdentityMap<>();
        List<Shy> keys = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Shy key = new Shy();
            keys.add(key);
            map.put(key, i);
        }
        int walked = 0;
        for (Map.Entry<Shy, Integer> entry : map.entrySet()) {
            if (entry.getValue() >= 0) {
                assertSame(keys.get(entry.getValue()), entry.getKey());
                walked++;
            }
            if (map.size() < 50) {
                map.put(new Shy(), -1); // no ConcurrentModificationException
            }
        }
        assertEquals(5, walked);
        for (Iterator<Map.Entry<Shy, Integer>> all = map.entrySet().iterator(); all.hasNext(); ) {
            if (all.next().getValue() <= 0) {
                all.remove();
            }
        }
        assertEquals(4, map.size());
        assertEquals(4, map.keySet().size());
        assertEquals(10, map.values().stream().mapToInt(Integer::intValue).sum());
        assertTrue(map.keySet().contains(keys.get(4)));
        map.clear();
        assertEquals(0, map.entrySet().size());
    }

    @Test
    @DisplayName("the one in order is walked in the order its keys were first put")
    void inOrderKeepsTheOrder() {
        Map<Shy, Integer> map = IdentityMap.inOrder();
        List<Shy> keys = List.of(new Shy(), new Shy(), new Shy(), new Shy());
        for (int i = 0; i < 4; i++) {
            map.put(keys.get(3 - i), i);
        }
        map.put(keys.get(3), 9);
        assertEquals(List.of(9, 1, 2, 3), new ArrayList<>(map.values()));
    }

    @Test
    @DisplayName("a copy has what the map had, in its order, and is not changed by it or by anybody")
    void aCopyStaysAsItIs() {
        Map<Shy, Integer> map = IdentityMap.inOrder();
        Shy first = new Shy();
        map.put(first, 1);
        map.put(new Shy(), 2);
        Map<Shy, Integer> copy = IdentityMap.copyOf(map);
        Set<Shy> keys = IdentityMap.copyOf(map.keySet());
        map.clear();
        assertEquals(List.of(1, 2), new ArrayList<>(copy.values()));
        assertEquals(1, copy.get(first));
        assertEquals(2, keys.size());
        assertTrue(keys.contains(first));
        assertThrows(UnsupportedOperationException.class, () -> copy.remove(first));
        assertThrows(UnsupportedOperationException.class, () -> keys.remove(first));
    }

    @Test
    @DisplayName("a set of keys tells equal ones apart, and says whether one is new")
    void aSetOfKeys() {
        Set<ThreadFactory> set = IdentityMap.newKeySet();
        ThreadFactory one = new Named("worker");
        assertTrue(set.add(one));
        assertFalse(set.add(one));
        assertTrue(set.add(new Named("worker")));
        assertEquals(2, set.size());
        assertTrue(set.remove(one));
        assertFalse(set.contains(one));
    }

    @Test
    @DisplayName("a value is made once when several threads ask for it at the same moment")
    void aValueIsMadeOnce() throws InterruptedException {
        for (int round = 0; round < 50; round++) {
            Map<Shy, Object> map = new IdentityMap<>();
            Shy key = new Shy();
            AtomicInteger made = new AtomicInteger();
            CountDownLatch go = new CountDownLatch(1);
            List<Thread> threads = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                Thread thread = new Thread(() -> {
                    try {
                        go.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    map.computeIfAbsent(key, same -> made.incrementAndGet());
                });
                thread.start();
                threads.add(thread);
            }
            go.countDown();
            for (Thread thread : threads) {
                thread.join();
            }
            assertEquals(1, made.get());
        }
    }
}
