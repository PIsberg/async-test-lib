package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Invariants: cumulative counter sum and histogram count equal what was recorded, also with collections during recording. */
class OtelCounterProbeTest {
    private static final AttributeKey<String> K = AttributeKey.stringKey("k");
    private SdkMeterProvider provider;
    private InMemoryMetricReader reader;
    private LongCounter counter;
    private DoubleHistogram histogram;
    private final AtomicInteger adds = new AtomicInteger();
    private final AtomicInteger observations = new AtomicInteger();

    @BeforeEach
    void setUp() {
        reader = InMemoryMetricReader.create();
        provider = SdkMeterProvider.builder().registerMetricReader(reader).build();
        counter = provider.get("probe").counterBuilder("probe.count").build();
        histogram = provider.get("probe").histogramBuilder("probe.hist").build();
    }

    @AfterEach
    void tearDown() {
        long sum = 0;
        long count = 0;
        for (MetricData m : reader.collectAllMetrics()) {
            if (m.getName().equals("probe.count")) {
                for (var p : m.getLongSumData().getPoints()) sum += p.getValue();
            } else if (m.getName().equals("probe.hist")) {
                for (var p : m.getHistogramData().getPoints()) count += p.getCount();
            }
        }
        provider.close();
        assertEquals(adds.get(), sum, "counter adds");
        assertEquals(observations.get(), count, "histogram records");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void recordsEverything() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        Attributes a = Attributes.of(K, "v" + r.nextInt(16));
        counter.add(1, a);
        adds.incrementAndGet();
        histogram.record(r.nextDouble(), a);
        observations.incrementAndGet();
        if (r.nextInt(20) == 0) {
            reader.collectAllMetrics();
        }
    }
}
