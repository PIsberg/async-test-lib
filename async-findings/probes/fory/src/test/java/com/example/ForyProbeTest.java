package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.fory.Fory;
import org.apache.fory.ThreadSafeFory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * One shared ThreadSafeFory, cold, with asynchronous serializer compilation: every thread gets back
 * exactly the object it serialized, including through nested collections and shared references.
 * A cross-thread buffer or reference-table mix-up would hand one caller another caller's data.
 */
class ForyProbeTest {
    public static final class Line {
        public String sku;
        public long cents;
        public Line() { }
        Line(String sku, long cents) { this.sku = sku; this.cents = cents; }
        @Override public boolean equals(Object o) { return o instanceof Line l && l.cents == cents && l.sku.equals(sku); }
        @Override public int hashCode() { return sku.hashCode(); }
    }

    public static final class Order {
        public String owner;
        public int number;
        public List<Line> lines;
        public Map<String, Integer> tags;
        public Line first;
        public byte[] blob;
        public Order() { }
    }

    static ThreadSafeFory fory;

    @BeforeAll
    static void start() {
        fory = Fory.builder().withXlang(false).withRefTracking(true).withAsyncCompilation(true).buildThreadSafeFory();
        fory.register(Line.class);
        fory.register(Order.class);
    }

    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();
    final Map<String, AtomicInteger> failures = new ConcurrentHashMap<>();

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " roundTrips=" + bodies.get() * 20 + " wrong=" + wrong + " errors=" + errors + " " + failures);
        assertEquals(0, wrong.get(), "a caller got data that is not its own");
        assertEquals(0, errors.get(), "serialization threw");
    }

    @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 600_000)
    void body() {
        int n = bodies.getAndIncrement();
        try {
            for (int i = 0; i < 20; i++) {
                Order o = new Order();
                o.owner = "owner-" + n + "-" + i;
                o.number = n * 100 + i;
                o.lines = new ArrayList<>();
                for (int j = 0; j <= (n + i) % 9; j++) o.lines.add(new Line(o.owner + "/" + j, o.number + j));
                o.tags = new LinkedHashMap<>(Map.of(o.owner, o.number));
                o.first = o.lines.get(0);
                o.blob = o.owner.repeat(1 + i * 7).getBytes();
                Order r = (Order) fory.deserialize(fory.serialize(o));
                if (!r.owner.equals(o.owner) || r.number != o.number || !r.lines.equals(o.lines) || !r.tags.equals(o.tags)
                        || r.first != r.lines.get(0) || !java.util.Arrays.equals(r.blob, o.blob)) {
                    wrong.incrementAndGet();
                }
            }
        } catch (Throwable t) {
            errors.incrementAndGet();
            failures.computeIfAbsent(t.getClass().getSimpleName(), k -> new AtomicInteger()).incrementAndGet();
            if (errors.get() < 3) t.printStackTrace(System.out);
        }
    }
}
