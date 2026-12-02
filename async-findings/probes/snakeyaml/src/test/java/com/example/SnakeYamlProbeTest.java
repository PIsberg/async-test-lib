package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.representer.Representer;
import se.deversity.asynctest.AsyncTest;

/** One Yaml per body (the documented safe use) over shared static resolver and tag state: load and dump must equal a single-thread reference. */
class SnakeYamlProbeTest {
    static final String DOC = "a: 1\nb: 2.5\nc: true\nd: null\ne: 2001-12-14\nf: [1, 2, {x: y}]\ng: !!binary aGk=\nh: 0x1F\ni: '123'\n";
    String wantDump;
    Object wantLoad;
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    static Yaml yaml() {
        LoaderOptions lo = new LoaderOptions();
        DumperOptions d = new DumperOptions();
        d.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        return new Yaml(new SafeConstructor(lo), new Representer(d), d, lo);
    }

    @BeforeEach
    void setUp() {
        wantLoad = yaml().load(DOC);
        wantDump = yaml().dump(wantLoad);
    }

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " wrong=" + wrong + " errors=" + errors);
        assertEquals(0, errors.get(), "a load or dump threw");
        assertEquals(0, wrong.get(), "a result differed from the reference");
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try {
            Yaml y = yaml();
            Object o = y.load(DOC);
            if (!String.valueOf(o).equals(String.valueOf(wantLoad)) && !(o instanceof Map)) wrong.incrementAndGet();
            if (!((Map<?, ?>) o).keySet().equals(((Map<?, ?>) wantLoad).keySet())) wrong.incrementAndGet();
            if (!y.dump(o).equals(wantDump)) wrong.incrementAndGet();
            Object k = yaml().load("- " + n + "\n- " + (n + 0.5) + "\n- v" + n + "\n");
            if (!k.equals(List.of(n, n + 0.5, "v" + n))) wrong.incrementAndGet();
        } catch (Throwable e) {
            errors.incrementAndGet();
            if (errors.get() < 4) System.out.println("PROBE error " + e);
        }
    }
}
