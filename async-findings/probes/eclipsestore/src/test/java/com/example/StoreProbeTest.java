package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.store.storage.embedded.types.EmbeddedStorage;
import org.eclipse.store.storage.embedded.types.EmbeddedStorageManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Threads append to lists of their own under one persisted root and store them concurrently on one
 * storage manager. After a restart every stored entry is there, in order, with its own content.
 */
class StoreProbeTest {
    static final int THREADS = 8;

    public static final class Entry {
        String text;
        int seq;
        Entry(String text, int seq) { this.text = text; this.seq = seq; }
    }

    public static final class Root {
        final List<List<Entry>> lanes = new ArrayList<>();
    }

    static Path dir;
    static Root root;
    static EmbeddedStorageManager storage;

    @BeforeAll
    static void start() throws Exception {
        dir = Files.createTempDirectory("estore-probe");
        root = new Root();
        for (int i = 0; i < THREADS; i++) root.lanes.add(new ArrayList<>());
        storage = EmbeddedStorage.start(root, dir);
    }

    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger lanesTaken = new AtomicInteger();
    final ThreadLocal<Integer> lane = new ThreadLocal<>();
    final Map<Thread, Integer> laneOf = new ConcurrentHashMap<>();
    final Map<String, AtomicInteger> failures = new ConcurrentHashMap<>();

    @AfterEach
    void check() {
        int written = root.lanes.stream().mapToInt(List::size).sum();
        storage.shutdown();
        Root read = new Root();
        EmbeddedStorageManager again = EmbeddedStorage.start(read, dir);
        Root loaded = (Root) again.root();
        int found = 0, wrong = 0;
        for (int i = 0; i < loaded.lanes.size(); i++) {
            List<Entry> l = loaded.lanes.get(i);
            for (int s = 0; s < l.size(); s++) {
                found++;
                if (l.get(s) == null || l.get(s).seq != s || !l.get(s).text.equals("lane" + i + "#" + s)) wrong++;
            }
        }
        again.shutdown();
        System.out.println("PROBE bodies=" + bodies + " written=" + written + " foundAfterRestart=" + found + " wrong=" + wrong + " failures=" + failures);
        assertEquals(written, found, "a stored entry is missing after restart");
        assertEquals(0, wrong, "an entry came back damaged");
        assertEquals(Map.of().toString(), failures.toString());
    }

    @AsyncTest(threads = THREADS, invocations = 40, detectAll = true, timeoutMs = 600_000)
    void body() {
        int n = bodies.getAndIncrement();
        // eight bodies run per round, so n % THREADS gives each body of a round a lane of its own
        int mine = n % THREADS;
        try {
            List<Entry> l = root.lanes.get(mine);
            for (int i = 0; i < 5; i++) {
                l.add(new Entry("lane" + mine + "#" + l.size(), l.size()));
                storage.store(l);
            }
        } catch (Throwable t) {
            if (failures.computeIfAbsent(t.getClass().getSimpleName(), k -> new AtomicInteger()).incrementAndGet() < 3) t.printStackTrace(System.out);
        }
    }
}
