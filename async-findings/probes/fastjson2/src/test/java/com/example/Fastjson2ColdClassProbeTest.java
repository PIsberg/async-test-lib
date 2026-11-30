package com.example;

import com.alibaba.fastjson2.JSON;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import se.deversity.asynctest.AsyncTest;

/** Invariant: concurrent toJSONString/parseObject on cold classes (reader/writer creation races) round-trip every object. */
class Fastjson2ColdClassProbeTest {

    public static class BeanA { public List<String> tags = new java.util.ArrayList<>(); private String name; private int n; public BeanA() {} public BeanA(String s, int n) { name = s; this.n = n; } public String getName() { return name; } public void setName(String s) { name = s; } public int getN() { return n; } public void setN(int n) { this.n = n; } }
    public static class BeanB { public List<String> tags = new java.util.ArrayList<>(); private String name; private int n; public BeanB() {} public BeanB(String s, int n) { name = s; this.n = n; } public String getName() { return name; } public void setName(String s) { name = s; } public int getN() { return n; } public void setN(int n) { this.n = n; } }
    public static class BeanC { public List<String> tags = new java.util.ArrayList<>(); private String name; private int n; public BeanC() {} public BeanC(String s, int n) { name = s; this.n = n; } public String getName() { return name; } public void setName(String s) { name = s; } public int getN() { return n; } public void setN(int n) { this.n = n; } }
    public static class BeanD { public List<String> tags = new java.util.ArrayList<>(); private String name; private int n; public BeanD() {} public BeanD(String s, int n) { name = s; this.n = n; } public String getName() { return name; } public void setName(String s) { name = s; } public int getN() { return n; } public void setN(int n) { this.n = n; } }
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
    void roundTrips() {
        int i = ThreadLocalRandom.current().nextInt(1 << 20);
        String s = "v" + i;
        Object b = bean(i, s, i);
        try {
            String json = JSON.toJSONString(b);
            Object back = JSON.parseObject(json, b.getClass());
            if (!json.equals(JSON.toJSONString(back)) || !json.contains("\"name\":\"" + s + "\"")) {
                wrong.incrementAndGet();
            }
        } catch (Throwable e) {
            fail(e);
        }
    }
}
