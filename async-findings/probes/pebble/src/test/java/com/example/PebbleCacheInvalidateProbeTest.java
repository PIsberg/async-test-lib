package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.pebbletemplates.pebble.PebbleEngine;
import io.pebbletemplates.pebble.loader.StringLoader;
import io.pebbletemplates.pebble.template.PebbleTemplate;
import java.io.StringWriter;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Invariant: a shared PebbleEngine renders every template right while another thread now and then invalidates its template cache. */
class PebbleCacheInvalidateProbeTest {
    private PebbleEngine engine;
    private final AtomicInteger wrong = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();
    private final Map<String, StackTraceElement[]> firstByType = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() {
        engine = new PebbleEngine.Builder().loader(new StringLoader()).build();
    }

    @AfterEach
    void tearDown() {
        firstByType.forEach((k, st) -> System.out.println("PROBE-EXC " + k + "\n  at " + String.join("\n  at ", java.util.Arrays.stream(st).limit(10).map(String::valueOf).toList())));
        assertEquals(0, errors.get(), "getTemplate/evaluate/invalidate calls that threw");
        assertEquals(0, wrong.get(), "renders with the wrong text");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void renderWhileInvalidating() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        try {
            if (r.nextInt(15) == 0) {
                engine.getTemplateCache().invalidateAll();
                return;
            }
            int t = r.nextInt(8);
            PebbleTemplate tpl = engine.getTemplate("[" + t + "]{{ name }}:{% for i in items %}<{{ i }}>{% endfor %}");
            int i = r.nextInt(1000);
            StringWriter w = new StringWriter();
            tpl.evaluate(w, Map.of("name", "v" + i, "items", java.util.List.of(i, i + 1)));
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
