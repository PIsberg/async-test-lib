package com.example;

import java.util.concurrent.atomic.AtomicReferenceArray;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/**
 * About async-test-lib itself, no Hollow. One thread reads every element of an AtomicReferenceArray once, in an
 * ordinary test. Run with -Dtest=ArrayScanTest -Dprobe.stuck=true and an agent that has fields=true (see the report), and with -Dprobe.agent=.
 */
@EnabledIfSystemProperty(named = "probe.stuck", matches = "true")
class ArrayScanTest {
    static int scan(AtomicReferenceArray<Object> a) {
        int found = 0;
        for (int i = 0; i < a.length(); i++) {
            if (a.get(i) != null) found++;
        }
        return found;
    }

    @Test
    void scans() {
        scan(new AtomicReferenceArray<>(1000));
        for (int n : new int[] {5_000, 10_000, 20_000, 40_000, 80_000}) {
            var a = new AtomicReferenceArray<Object>(n);
            long t0 = System.nanoTime();
            scan(a);
            long t1 = System.nanoTime();
            scan(a);
            long t2 = System.nanoTime();
            System.out.println("RESULT elements=" + n + " first scan " + (t1 - t0) / 1_000_000 + " ms, second " + (t2 - t1) / 1_000_000 + " ms");
        }
    }
}
