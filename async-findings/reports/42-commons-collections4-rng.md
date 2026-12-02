# commons-collections4 4.6.0 and commons-rng 1.7: no defect found

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. commons-collections4 4.6.0 and commons-rng (simple, sampling, client-api, core) 1.7 are the newest releases without a pre-release suffix in Maven Central metadata (read 2026-12-02). Probes `commons-collections4/` and `commons-rng/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, 6 threads, license mock mode. Each probe ran once.

## commons-collections4 4.6.0: clean

`Collections4ProbeTest`, 6 x 200 = 1200 bodies on the classes documented as thread-safe: a `StaticBucketMap` (put, get, remove of even keys), a `MapUtils.synchronizedMap` over a `LazyMap` whose factory counts its calls (16 keys), and a `QueueUtils.synchronizedQueue` over a `CircularFifoQueue` of 64. After the run: bucket size 600 (= 1200 puts - 600 removes), 16 lazy keys and 16 factory calls (once per key), queue size 64, no wrong read, nothing threw. Passed, no detector output.

## commons-rng 1.7: clean

`RngProbeTest`, 6 x 100 = 600 bodies: each body creates a seeded generator through `RandomSource.create(seed)` for one of seven sources (XO_RO_SHI_RO_128_PP, XO_SHI_RO_256_SS, PCG_RXS_M_XS_64, SPLIT_MIX_64, MT, WELL_19937_C, L64_X128_MIX), XORs 100 `nextLong` values, and sums 100 Gaussian samples from a Ziggurat-based `GaussianSampler`. Both must equal a reference computed once, by the first body to arrive, under a lock; that first body compares nothing, so 599 of 600 bodies compared. All equal, nothing threw. Passed, no detector output.

## What this says

No library defect and no detector report of any tier on either probe. Not probed: the unsynchronised collections4 maps (documented not thread-safe), `RandomSource.create()` with no seed (the seed-source path), and `JumpableUniformRandomProvider` splitting.

## Not verified

- One run of each probe, JDK 27 only, 1.15.0 only.
- The rng reference came from the library itself on one thread; it proves the seeded sequences are stable under concurrency, not that they are correct.
