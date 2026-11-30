package com.example;

import java.io.StringWriter;
import java.util.concurrent.ThreadLocalRandom;
import org.apache.velocity.Template;
import org.apache.velocity.VelocityContext;
import org.apache.velocity.app.VelocityEngine;
import org.apache.velocity.runtime.resource.loader.StringResourceLoader;
import org.apache.velocity.runtime.resource.util.StringResourceRepository;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Invariant: one initialised VelocityEngine; concurrent getTemplate (cache churn) + merge renders the right text. */
class VelocitySharedEngineProbeTest {

    public static class BeanA { private String name; private int n; public BeanA() {} public BeanA(String s, int n) { name = s; this.n = n; } public String getName() { return name; } public void setName(String s) { name = s; } public int getN() { return n; } public void setN(int n) { this.n = n; } }
    public static class BeanB { private String name; private int n; public BeanB() {} public BeanB(String s, int n) { name = s; this.n = n; } public String getName() { return name; } public void setName(String s) { name = s; } public int getN() { return n; } public void setN(int n) { this.n = n; } }
    public static class BeanC { private String name; private int n; public BeanC() {} public BeanC(String s, int n) { name = s; this.n = n; } public String getName() { return name; } public void setName(String s) { name = s; } public int getN() { return n; } public void setN(int n) { this.n = n; } }
    public static class BeanD { private String name; private int n; public BeanD() {} public BeanD(String s, int n) { name = s; this.n = n; } public String getName() { return name; } public void setName(String s) { name = s; } public int getN() { return n; } public void setN(int n) { this.n = n; } }
    static Object bean(int i, String s, int n) { return switch (i & 3) { case 0 -> new BeanA(s, n); case 1 -> new BeanB(s, n); case 2 -> new BeanC(s, n); default -> new BeanD(s, n); }; }
    static Object empty(int i) { return switch (i & 3) { case 0 -> new BeanA(); case 1 -> new BeanB(); case 2 -> new BeanC(); default -> new BeanD(); }; }

    private final java.util.concurrent.atomic.AtomicInteger wrong = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.Map<String, StackTraceElement[]> firstByType = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger errors = new java.util.concurrent.atomic.AtomicInteger();
    void fail(Throwable e) {
        errors.incrementAndGet();
        firstByType.putIfAbsent(String.valueOf(e), e.getStackTrace());
    }
    @org.junit.jupiter.api.AfterEach
    void report() {
        firstByType.forEach((k, st) -> System.out.println("PROBE-EXC " + k + "\n  at " + String.join("\n  at ", java.util.Arrays.stream(st).limit(10).map(String::valueOf).toList())));
        org.junit.jupiter.api.Assertions.assertEquals(0, errors.get(), "operations that threw");
        org.junit.jupiter.api.Assertions.assertEquals(0, wrong.get(), "operations that returned a wrong result");
    }

    private VelocityEngine engine;

    @BeforeEach
    void setUp() {
        engine = new VelocityEngine();
        engine.setProperty("resource.loaders", "string");
        engine.setProperty("resource.loader.string.class", StringResourceLoader.class.getName());
        engine.setProperty("resource.loader.string.cache", "true");
        engine.setProperty("resource.manager.cache.default_size", "4");
        engine.setProperty("resource.loader.string.repository.name", "probe" + System.nanoTime());
        engine.init();
        StringResourceRepository repo = StringResourceLoader.getRepository((String) engine.getProperty("resource.loader.string.repository.name"));
        for (int t = 0; t < 16; t++) {
            repo.putStringResource("t" + t, "[" + t + "]$b.name:$b.n");
        }
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void renders() {
        int i = ThreadLocalRandom.current().nextInt(1 << 20);
        int t = i % 16;
        String s = "v" + i;
        try {
            Template tpl = engine.getTemplate("t" + t);
            VelocityContext ctx = new VelocityContext();
            ctx.put("b", bean(i, s, i));
            StringWriter w = new StringWriter();
            tpl.merge(ctx, w);
            if (!("[" + t + "]" + s + ":" + i).equals(w.toString())) {
                wrong.incrementAndGet();
                firstByType.putIfAbsent("WRONG " + w, new StackTraceElement[0]);
            }
        } catch (Throwable e) {
            fail(e);
        }
    }
}
