package com.example;

import java.util.concurrent.ThreadLocalRandom;
import org.apache.commons.jexl3.JexlBuilder;
import org.apache.commons.jexl3.JexlEngine;
import org.apache.commons.jexl3.MapContext;
import org.apache.commons.jexl3.introspection.JexlPermissions;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Invariant: one shared JexlEngine (documented thread-safe) with a small expression cache gives the right result from every thread. */
class JexlSharedEngineProbeTest {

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

    private JexlEngine jexl;

    @BeforeEach
    void setUp() {
        jexl = new JexlBuilder().cache(8).strict(true).permissions(JexlPermissions.UNRESTRICTED).create();
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void evaluates() {
        int i = ThreadLocalRandom.current().nextInt(1 << 20);
        String s = "v" + i;
        Object b = bean(i, s, i);
        int k = i % 16;
        try {
            MapContext ctx = new MapContext();
            ctx.set("b", b);
            ctx.set("k", k);
            Object r1 = jexl.createExpression("b.name.length() + b.n + " + k).evaluate(ctx);
            Object r2 = jexl.createScript("var x = b.n; b.setN(x + k); b.n").execute(ctx);
            if (!Integer.valueOf(s.length() + i + k).equals(r1) || !Integer.valueOf(i + k).equals(r2)) {
                wrong.incrementAndGet();
            }
        } catch (Throwable e) {
            fail(e);
        }
    }
}
