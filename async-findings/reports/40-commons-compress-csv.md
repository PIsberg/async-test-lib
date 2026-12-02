# commons-compress 1.28.0 and commons-csv 1.14.1: no defect found

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. commons-compress 1.28.0, commons-csv 1.14.1 and org.tukaani:xz 1.12 are the newest releases without a pre-release suffix in Maven Central metadata (read 2026-12-02). Probes `commons-compress/` and `commons-csv/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, 6 threads, license mock mode.

## commons-compress 1.28.0: clean

`CompressProbeTest`, 6 x 20 = 120 bodies through the shared `CompressorStreamFactory` singleton and `ArchiveStreamFactory.DEFAULT`: each body compresses 3000 to 3500 bytes with one of gzip, bzip2, xz, deflate, framed LZ4 and framed Snappy and decompresses them, then writes and reads one entry with one of zip, tar, jar, cpio and ar. All 120 round trips returned the input bytes, nothing threw. Passed, no detector output.

**Probe bug, fixed.** The first run used 6 x 40 and no xz jar, so every xz body threw `NoClassDefFoundError: org/tukaani/xz/FilterOptions` (22 errors), which is the optional dependency being absent, not a library defect. I added org.tukaani:xz 1.12 and halved the invocations.

**Not explained: the run is slow.** 120 bodies took 226.9 s under the agent, about 1.9 s per body, and the first run reached only 22 of 40 rounds in the 300 s budget. I did not run it without the agent or profile it, so I make no claim about the cause (xz and bzip2 encoder allocation, the agent, or both). The detectors reported nothing.

## commons-csv 1.14.1: clean

`CsvProbeTest`, 6 x 100 = 600 bodies over the shared immutable `CSVFormat` constants (DEFAULT, EXCEL, RFC4180, TDF, MYSQL, POSTGRESQL_CSV): print five records, parse them back, compare. Every round trip was equal. Passed, no detector output.

## What this says

No library defect, no detector report of any tier. Not probed: compress's `ZipFile` and `SevenZFile` on shared channels, `ParallelScatterZipCreator`, and CSV with quoting-heavy values.

## Not verified

- One run of each probe, JDK 27 only, 1.15.0 only.
- The slowness of the compress probe is unexplained.
