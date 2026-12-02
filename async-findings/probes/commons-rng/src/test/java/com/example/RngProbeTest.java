package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.rng.UniformRandomProvider;
import org.apache.commons.rng.sampling.distribution.ContinuousSampler;
import org.apache.commons.rng.sampling.distribution.GaussianSampler;
import org.apache.commons.rng.sampling.distribution.ZigguratSampler;
import org.apache.commons.rng.simple.RandomSource;
import org.junit.jupiter.api.AfterEach;
import se.deversity.asynctest.AsyncTest;

/** Seeded generators and samplers created per body must reproduce a single-thread reference: the factory and seeding path hold no shared state. */
class RngProbeTest {
    static final RandomSource[] SOURCES = {RandomSource.XO_RO_SHI_RO_128_PP, RandomSource.XO_SHI_RO_256_SS, RandomSource.PCG_RXS_M_XS_64, RandomSource.SPLIT_MIX_64, RandomSource.MT, RandomSource.WELL_19937_C, RandomSource.L64_X128_MIX};
    final long[] wantLong = new long[SOURCES.length];
    final double[] wantGauss = new double[SOURCES.length];
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();
    boolean ready;

    long drawLong(int i) {
        UniformRandomProvider p = SOURCES[i].create(12345L);
        long x = 0;
        for (int k = 0; k < 100; k++) x ^= p.nextLong();
        return x;
    }

    double drawGauss(int i) {
        UniformRandomProvider p = SOURCES[i].create(777L);
        ContinuousSampler g = GaussianSampler.of(ZigguratSampler.NormalizedGaussian.of(p), 5, 2);
        double s = 0;
        for (int k = 0; k < 100; k++) s += g.sample();
        return s;
    }

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " wrong=" + wrong + " errors=" + errors);
        assertEquals(0, errors.get(), "a generator call threw");
        assertEquals(0, wrong.get(), "a seeded sequence differed from the reference");
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try {
            synchronized (this) {
                if (!ready) {
                    for (int i = 0; i < SOURCES.length; i++) { wantLong[i] = drawLong(i); wantGauss[i] = drawGauss(i); }
                    ready = true;
                    return;
                }
            }
            int i = n % SOURCES.length;
            if (drawLong(i) != wantLong[i]) wrong.incrementAndGet();
            if (drawGauss(i) != wantGauss[i]) wrong.incrementAndGet();
        } catch (Throwable e) {
            errors.incrementAndGet();
            if (errors.get() < 4) System.out.println("PROBE error " + e);
        }
    }
}
