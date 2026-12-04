# Delta Kernel 4.4.1: concurrent commits to a local table can leave it unreadable (high, on storage Delta documents as possibly unsupported)

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. io.delta:delta-kernel-api, delta-kernel-defaults and delta-storage 4.4.1 (latest in Maven Central metadata, read 2026-12-04), hadoop-client 3.5.0 (latest) and 3.4.2 (the version delta-kernel-defaults declares). Probe `delta-kernel/`, agent `fields=true;collections=true`, `includes=com.example;io.delta`, license mock mode.

**Run on Linux:** WSL2 (kernel 6.18, ext4), Temurin 21.0.13.1, 16 cores. Compiled on Windows with JDK 27 for release 21; Hadoop's local filesystem needs `winutils` on Windows, which was not installed. `run-wsl.sh` runs a class with the resolved classpath.

Picked for severity: a Delta table's log is the table; a commit reported successful and then gone, or a log that cannot be read, is data loss.

**What Delta already says.** The [storage configuration page](https://docs.delta.io/delta-storage/): "Delta Lake on local file system may not support concurrent transactional writes. This is because the local file system may or may not provide atomic renames. So you should not use the local file system for testing concurrent writes." So this is not a broken promise. What the page does not say is how it fails, and the guard in the code that looks as if it covers one JVM does not run.

## Two writers in one JVM can corrupt the table [high]

`Plain.java` (no async-test-lib): threads make blind appends of one file each, 25 per thread, through the public Kernel API; then the table is read back. Three runs per Hadoop version, six in all:

| Writers | Table afterwards |
|---|---|
| 1 (control) | readable, 25 / 25, in all 6 runs |
| 2 | 3 runs unreadable; 1 readable with 1 reported commit missing; 2 clean |
| 8, shared `Engine` or one per thread (12 cases) | **unreadable in all 12** (`ChecksumException` on a `_delta_log` JSON file); after removing the `.crc` files, 1 or 2 commits that `commit()` had reported were not in the table |
| 8, caller holding one lock around each append | readable, 200 / 200 |

Once a log file fails its checksum, every later read and commit fails, so most threads stop early. Deleting the `.crc` sidecars in `_delta_log` made every corrupted table readable again; the overwritten commits stay lost.

The primitive underneath, `HDFSLogStore.write(path, ..., overwrite=false)` with 8 threads on the same new path, 200 paths: 6 to 18 paths per run had **more than one successful writer**, whether the log store was shared or not.

### Cause

`HDFSLogStore.write` takes a lock only if `path.getFileSystem(conf) instanceof RawLocalFileSystem`. For a `file:` path with a default configuration, Hadoop returns `LocalFileSystem`, which wraps a `RawLocalFileSystem` and is not one (printed by the probe). So `exists` and `rename` run unguarded. `FileContext`'s rename for the local filesystem is itself a check followed by a rename, and on the checksummed local filesystem it renames the data file and its `.crc` file in two steps (`ChecksumFs.renameInternal`, `AbstractFileSystem.renameInternal`, read in hadoop-common 3.5.0). Two writers of the same version can therefore both succeed, and one's data can end up beside the other's checksum.

In 4.4.1 the lock would also be per instance, and `HadoopOutputFile.writeAtomically` creates a log store per write. Upstream [#7567](https://github.com/delta-io/delta/pull/7567) (merged 2026-08-31) made the lock static for this reason, but kept the same condition. **`HDFSLogStore.java` from `master`, compiled over the released jars, behaved like 4.4.1:** 8 writers unreadable in 6 of 6 cases, 8 to 23 paths with two winners.

Candidate fix, tried on that `master` file: also take the lock when the filesystem is a `LocalFileSystem`. With that one condition added, every case was clean: all appends present and readable, exactly 200 successes for 200 paths, three runs. The patched copy is not committed. It cannot protect writers in separate processes.

A search of delta-io/delta issues and pull requests (three queries) and one web search found no report of the checksum corruption or of the condition not matching. Not reported upstream.

### Scope

- `file:` tables with the default `HDFSLogStore`. HDFS, S3, Azure and GCS use other paths and were not run.
- Concurrent writers to one table. A single writer was never affected.
- Delta Spark ships the same `delta-storage` artifact; Spark was not run.

## async-test-lib

`DeltaAppendProbeTest` (4 threads, 25 rounds, agent attached) reproduces it: 11 appends reported committed, 89 failed, and reading the table afterwards throws `ChecksumException`. The probe's own `@AfterAll` caught it. No detector reported anything; the race is between two calls into the filesystem, which none of them models. No new async-test-lib issue.

## Not verified

- Windows and macOS.
- Native Linux; only WSL2 on ext4.
- Writers in separate JVMs.
- Updates, deletes, checkpoints and schema changes; only blind appends.
- The candidate fix against Delta's test suite.

## Also this iteration

#1793, #1796, #1797, #1800, #1805, #1806 and #1810 were open at the start. A Temurin 21 JDK was unpacked into `/tmp/atl-jdk` in the Ubuntu-22.04 WSL distribution for the runs.
