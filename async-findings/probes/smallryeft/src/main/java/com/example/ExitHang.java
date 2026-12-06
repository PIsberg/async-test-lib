package com.example;

import java.time.temporal.ChronoUnit;
import io.smallrye.faulttolerance.api.Guard;

/** Uses one Guard from main and returns without StandaloneFaultTolerance.shutdown(): does the JVM exit? */
public final class ExitHang {
    public static void main(String[] a) throws Exception {
        Guard g = Guard.create().withTimeout().duration(1, ChronoUnit.SECONDS).done().build();
        System.out.println("result=" + g.call(() -> 42, Integer.class));
        System.out.println("main returns, timer thread daemon=" + Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().startsWith("SmallRye")).map(t -> t.getName() + ":" + t.isDaemon()).toList());
    }
}
