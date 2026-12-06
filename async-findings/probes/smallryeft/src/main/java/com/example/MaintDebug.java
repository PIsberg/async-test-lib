package com.example;

import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import io.smallrye.faulttolerance.api.*;

public final class MaintDebug {
    public static void main(String[] a) throws Exception {
        int threads = Integer.parseInt(a[0]); int eps = Integer.parseInt(a[1]); long delay = Long.parseLong(a[2]);
        Map<String, Integer> kinds = new TreeMap<>();
        for (int e = 0; e < eps; e++) {
            String name = "x" + e;
            List<String> viaBuilder = new CopyOnWriteArrayList<>(), viaMaint = new CopyOnWriteArrayList<>();
            Guard g = Guard.create().withCircuitBreaker().name(name).requestVolumeThreshold(2).failureRatio(1.0).delay(delay, ChronoUnit.MILLIS).successThreshold(1)
                .onStateChange(s -> viaBuilder.add(s.name())).done().build();
            CircuitBreakerMaintenance m = CircuitBreakerMaintenance.get();
            m.onStateChange(name, s -> viaMaint.add(s.name()));
            long end = System.nanoTime() + 40_000_000L;
            ExecutorService ex = Executors.newFixedThreadPool(threads);
            List<Future<?>> fs = new ArrayList<>();
            for (int t = 0; t < threads; t++) fs.add(ex.submit(() -> { while (System.nanoTime() < end) { try { g.call(() -> { throw new IllegalStateException(); }, Integer.class); } catch (Exception x) { } } }));
            for (var f : fs) f.get();
            Thread.sleep(40);
            ex.shutdownNow();
            String real = m.currentState(name).name();
            String lastB = viaBuilder.isEmpty() ? "none" : viaBuilder.get(viaBuilder.size() - 1), lastM = viaMaint.isEmpty() ? "none" : viaMaint.get(viaMaint.size() - 1);
            kinds.merge("real=" + real + " lastBuilder=" + lastB + " lastMaintenance=" + lastM + (viaBuilder.equals(viaMaint) ? " sameSequence" : " DIFFERENT"), 1, Integer::sum);
        }
        System.out.println("threads=" + threads + " delay=" + delay + " " + kinds);
        io.smallrye.faulttolerance.standalone.StandaloneFaultTolerance.shutdown();
    }
}
