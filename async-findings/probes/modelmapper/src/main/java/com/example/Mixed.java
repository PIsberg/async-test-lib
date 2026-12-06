package com.example;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import org.modelmapper.ModelMapper;
import org.modelmapper.TypeToken;

/** One shared ModelMapper; threads map beans, lists through TypeToken and maps to beans, with converters used by some. */
public final class Mixed {
    public static class A {
        private String name;
        private int n;

        public String getName() { return name; }
        public void setName(String v) { name = v; }
        public int getN() { return n; }
        public void setN(int v) { n = v; }
    }

    public static class B {
        private String name;
        private long n;

        public String getName() { return name; }
        public void setName(String v) { name = v; }
        public long getN() { return n; }
        public void setN(long v) { n = v; }
    }

    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 16), seconds = Integer.getInteger("seconds", 30);
        var mapper = new ModelMapper();
        mapper.addConverter((org.modelmapper.spi.MappingContext<A, B> ctx) -> { var b = new B(); b.setName(ctx.getSource().getName()); b.setN(ctx.getSource().getN()); return b; }, A.class, B.class);
        var wrong = new LongAdder();
        var ok = new LongAdder();
        var errors = new ConcurrentHashMap<String, LongAdder>();
        var pool = Executors.newFixedThreadPool(threads);
        var done = new CountDownLatch(threads);
        long end = System.nanoTime() + seconds * 1_000_000_000L;
        for (int t = 0; t < threads; t++) {
            final int id = t;
            pool.execute(() -> {
                try {
                    long i = 0;
                    while (System.nanoTime() < end) {
                        i++;
                        var a = new A();
                        a.setName("n" + id + "-" + i);
                        a.setN((int) i);
                        switch ((int) (i % 3)) {
                            case 0 -> {
                                var b = mapper.map(a, B.class);
                                if (a.getName().equals(b.getName()) && b.getN() == i) ok.increment(); else wrong.increment();
                            }
                            case 1 -> {
                                var list = new ArrayList<A>(List.of(a, a));
                                List<B> out = mapper.map(list, new TypeToken<List<B>>() { }.getType());
                                if (out.size() == 2 && out.get(1).getName().equals(a.getName())) ok.increment(); else wrong.increment();
                            }
                            default -> {
                                var m = Map.of("name", a.getName(), "n", a.getN());
                                var b = mapper.map(m, B.class);
                                if (a.getName().equals(b.getName()) && b.getN() == i) ok.increment(); else wrong.increment();
                            }
                        }
                    }
                } catch (Throwable e) {
                    errors.computeIfAbsent(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).split("\n")[0], k -> new LongAdder()).increment();
                } finally {
                    done.countDown();
                }
            });
        }
        done.await(seconds + 60, TimeUnit.SECONDS);
        var err = new TreeMap<String, Long>();
        errors.forEach((k, v) -> err.put(k, v.sum()));
        System.out.println("RESULT " + threads + " threads, " + seconds + " s, one shared mapper: correct " + ok + ", wrong " + wrong + ", threads ended by exception " + err);
        System.exit(0);
    }
}
