package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.thoughtworks.xstream.XStream;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Invariant (XStream FAQ: an instance is thread-safe once configured): toXML/fromXML round-trips on cold classes from every thread. */
class XStreamSharedInstanceProbeTest {
    public static class P0 { String name; int n; java.util.List<String> tags = new java.util.ArrayList<>(); }
    public static class P1 { String name; int n; java.util.List<String> tags = new java.util.ArrayList<>(); }
    public static class P2 { String name; int n; java.util.List<String> tags = new java.util.ArrayList<>(); }
    public static class P3 { String name; int n; java.util.List<String> tags = new java.util.ArrayList<>(); }

    private XStream xs;
    private final AtomicInteger wrong = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();
    private final Map<String, StackTraceElement[]> firstByType = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() {
        xs = new XStream();
        xs.allowTypes(new Class[] {P0.class, P1.class, P2.class, P3.class});
    }

    @AfterEach
    void tearDown() {
        firstByType.forEach((k, st) -> System.out.println("PROBE-EXC " + k + "\n  at " + String.join("\n  at ", java.util.Arrays.stream(st).limit(10).map(String::valueOf).toList())));
        assertEquals(0, errors.get(), "round trips that threw");
        assertEquals(0, wrong.get(), "round trips that changed the object");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void roundTrips() {
        int i = ThreadLocalRandom.current().nextInt(1 << 20);
        try {
            Object o;
            String name = "v" + i;
            switch (i & 3) {
                case 0 -> { P0 p = new P0(); p.name = name; p.n = i; p.tags.add(name); o = p; }
                case 1 -> { P1 p = new P1(); p.name = name; p.n = i; p.tags.add(name); o = p; }
                case 2 -> { P2 p = new P2(); p.name = name; p.n = i; p.tags.add(name); o = p; }
                default -> { P3 p = new P3(); p.name = name; p.n = i; p.tags.add(name); o = p; }
            }
            Object back = xs.fromXML(xs.toXML(o));
            if (back.getClass() != o.getClass() || !xs.toXML(back).equals(xs.toXML(o))) {
                wrong.incrementAndGet();
            }
        } catch (Throwable e) {
            errors.incrementAndGet();
            firstByType.putIfAbsent(String.valueOf(e), e.getStackTrace());
        }
    }
}
