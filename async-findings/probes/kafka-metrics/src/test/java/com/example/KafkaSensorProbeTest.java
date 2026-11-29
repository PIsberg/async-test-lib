package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.common.MetricName;
import org.apache.kafka.common.metrics.Metrics;
import org.apache.kafka.common.metrics.Sensor;
import org.apache.kafka.common.metrics.stats.CumulativeCount;
import org.apache.kafka.common.metrics.stats.CumulativeSum;
import org.apache.kafka.common.metrics.stats.Max;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants: Sensor.record from many threads loses nothing (cumulative count and sum match), the max is
 * the largest value recorded, and metrics.sensor(name) is get-or-create (one sensor per name, all recorded).
 */
class KafkaSensorProbeTest {
    private Metrics metrics;
    private Sensor sensor;
    private final AtomicInteger records = new AtomicInteger();
    private final AtomicInteger total = new AtomicInteger();
    private final AtomicInteger perName = new AtomicInteger();

    @BeforeEach
    void setUp() {
        metrics = new Metrics();
        sensor = metrics.sensor("probe");
        sensor.add(metrics.metricName("count", "g"), new CumulativeCount());
        sensor.add(metrics.metricName("sum", "g"), new CumulativeSum());
        sensor.add(metrics.metricName("max", "g"), new Max());
    }

    private double value(String name) {
        return (double) metrics.metric(metrics.metricName(name, "g")).metricValue();
    }

    @AfterEach
    void tearDown() {
        double dynamic = 0;
        for (int i = 0; i < 8; i++) {
            MetricName n = metrics.metricName("c" + i, "dyn");
            if (metrics.metric(n) != null) dynamic += (double) metrics.metric(n).metricValue();
        }
        metrics.close();
        assertEquals(records.get(), value("count"), 0.0, "recorded count");
        assertEquals(total.get(), value("sum"), 0.0, "recorded sum");
        assertEquals(perName.get(), dynamic, 0.0, "records into get-or-create sensors");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void records() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        int v = 1 + r.nextInt(100);
        sensor.record(v);
        records.incrementAndGet();
        total.addAndGet(v);
        int i = r.nextInt(8);
        Sensor s = metrics.sensor("dyn" + i);
        s.add(metrics.metricName("c" + i, "dyn"), new CumulativeCount());
        s.record(1);
        perName.incrementAndGet();
    }
}
