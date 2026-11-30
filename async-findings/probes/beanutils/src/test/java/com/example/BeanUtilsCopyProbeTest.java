package com.example;

import java.util.concurrent.ThreadLocalRandom;
import org.apache.commons.beanutils.BeanUtils;
import org.apache.commons.beanutils.PropertyUtils;
import se.deversity.asynctest.AsyncTest;

/** Invariant: concurrent copyProperties / getProperty on cold classes copy every property right and never throw. */
class BeanUtilsCopyProbeTest {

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

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void copies() {
        int i = ThreadLocalRandom.current().nextInt(1 << 20);
        String s = "v" + i;
        Object src = bean(i, s, i);
        Object dst = empty(i + ThreadLocalRandom.current().nextInt(4));
        try {
            BeanUtils.copyProperties(dst, src);
            Object name = PropertyUtils.getProperty(dst, "name");
            Object n = PropertyUtils.getProperty(dst, "n");
            String desc = BeanUtils.getProperty(src, "n");
            if (!s.equals(name) || !Integer.valueOf(i).equals(n) || !String.valueOf(i).equals(desc)) {
                wrong.incrementAndGet();
            }
        } catch (Throwable e) {
            fail(e);
        }
    }
}
