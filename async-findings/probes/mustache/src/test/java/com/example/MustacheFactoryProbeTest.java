package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.github.mustachejava.DefaultMustacheFactory;
import com.github.mustachejava.Mustache;
import java.io.StringWriter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants for one shared DefaultMustacheFactory: compile(name) (cached) from many threads always yields a
 * working template, one Mustache instance per name, and every render is right.
 */
class MustacheFactoryProbeTest {
    private DefaultMustacheFactory factory;
    private final Map<String, Mustache> first = new ConcurrentHashMap<>();
    private final AtomicInteger distinct = new AtomicInteger();
    private final AtomicInteger wrong = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();
    private final Map<String, StackTraceElement[]> firstByType = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() {
        factory = new DefaultMustacheFactory();
    }

    @AfterEach
    void tearDown() {
        firstByType.forEach((k, st) -> System.out.println("PROBE-EXC " + k + "\n  at " + String.join("\n  at ", java.util.Arrays.stream(st).limit(10).map(String::valueOf).toList())));
        assertEquals(0, errors.get(), "compile/execute calls that threw");
        assertEquals(0, wrong.get(), "renders with the wrong text");
        assertEquals(0, distinct.get(), "compile(name) returned a second Mustache for one name");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void compileAndRender() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        int t = r.nextInt(8);
        String name = "t" + t + ".mustache";
        try {
            Mustache m = factory.compile(name);
            Mustache prev = first.putIfAbsent(name, m);
            if (prev != null && prev != m) distinct.incrementAndGet();
            int i = r.nextInt(1000);
            StringWriter w = new StringWriter();
            m.execute(w, Map.of("name", "v" + i, "items", List.of(i, i + 1))).flush();
            if (!("[" + t + "]v" + i + ":<" + i + "><" + (i + 1) + ">").equals(w.toString())) {
                wrong.incrementAndGet();
                firstByType.putIfAbsent("WRONG " + w, new StackTraceElement[0]);
            }
        } catch (Throwable e) {
            errors.incrementAndGet();
            firstByType.putIfAbsent(String.valueOf(e), e.getStackTrace());
        }
    }
}
