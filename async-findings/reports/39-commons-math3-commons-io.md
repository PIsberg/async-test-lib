# commons-math3 3.6.1 and commons-io 2.22.0 counting classes: no defect found

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. commons-math3 3.6.1 and commons-io 2.22.0 are the newest releases without a pre-release suffix in Maven Central metadata (read 2026-12-02). Probes `commons-math3/` and `commons-io/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, 6 threads, license mock mode. Each probe ran once.

Picked as a counter hunt: iteration 34's JGroups defect was a plain `++` statistic, so these probes target classes that keep counts and are documented thread-safe by name or by Javadoc.

## commons-math3 3.6.1 `Synchronized*Statistics`: clean

`MathSyncStatsProbeTest`, 6 x 400 = 2400 bodies, each adding its own index n (1 to 2400) to `SynchronizedSummaryStatistics`, `SynchronizedDescriptiveStatistics` and `SynchronizedMultivariateSummaryStatistics`, with reads of the mean and the 50th percentile in between. After the run: count 2400 and sum 2881200.0 (= 2400 x 2401 / 2) in all three, no exception. Passed. One AtomicityValidator report (PROMPT), not traced.

## commons-io 2.22.0 counting streams: clean

`IoCountingProbeTest`, 6 x 400 = 2400 bodies: a shared `CountingOutputStream` over the io `ByteArrayOutputStream` took 37-byte writes, and a shared `CountingInputStream` read 37-byte chunks. Byte count 88800, sink size 88800, input count 88800 and the bytes actually read 88800 all agreed. Passed, no detector output.

## What this says

No library defect, no VERDICT-tier report. Not probed: the unsynchronised math3 classes (documented not thread-safe), `FileUtils` against shared directories, and commons-io's `Tailer` and file monitors.

## Not verified

- One run of each probe, JDK 27 only, 1.15.0 only.
- The AtomicityValidator report was read, not traced.
