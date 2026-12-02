# SQLite JDBC 3.54.1.0 and Apache Derby 10.17.1.0: data intact; one async-test-lib defect found, one VERDICT lead unresolved

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. sqlite-jdbc 3.54.1.0, derby 10.17.1.0 and derbyshared 10.17.1.0 are the newest releases without a pre-release suffix in Maven Central metadata (read 2026-12-02). Probes `sqlite/` and `derby/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, 6 threads, license mock mode. Each probe ran once.

## SQLite JDBC 3.54.1.0: clean

`SqliteProbeTest`, 6 x 30 = 180 bodies against one WAL database file: each body opens its own connection, inserts a row and reads it back, and inserts one row through a shared connection inside a `synchronized` block (one whole statement at a time). Rows in both tables: 180 and 180, no wrong read, nothing threw. Passed, no detector output.

## Apache Derby 10.17.1.0: data intact, two signals

`DerbyProbeTest`, 6 x 30 = 180 bodies, one connection per body to one in-memory database: insert into a table with an identity column, read the row back. Rows 180, distinct identity values 180, no wrong read, no exception. Passed.

### 1. async-test-lib defect, filed as #1704 [P3]

The run printed `Detector NonAtomicConcurrentMapUpdateDetector failed during analysis and was skipped: java.lang.NullPointerException ... Map.of`. Cause, read in source: `String.valueOf(key)` at `NonAtomicConcurrentMapUpdateDetector.java:507` is null when a key's `toString()` returns null, and `Map.of("key", s.key, ...)` at line 552 then throws. **Reproduced** with a minimal control, `controls-1150/NullToStringKeyControlTest` (E40): E36's racing get-then-put with a null-`toString` key gives the same skipped-detector line and a passing test (`run-1150-E40.log`). Which Derby key has the null `toString` I did not identify. This is a detector that silently stops reporting, so a real race on such a map is invisible.

### 2. VERDICT lead, unresolved: LockLeakDetector

LockLeakDetector (VERDICT, HIGH) reported 5 `ReentrantLock`s "acquired 1 times but released only 0 times ... ReentrantLock.isLocked() confirms it: held by 'async-test-worker-N', which has finished" (workers 0, 1, 3, 3 and 5), each last acquired about 3.5 to 3.9 s before the report. The same text also lists them under "Currently Held Locks". The state is observed (`isLocked()`), not inferred.

What I checked: `derby/plain/DerbyLeakMain.java`, no agent and no async-test-lib, runs the same workload on 6 plain threads, then from `main` reads, updates, indexes and deletes every row and shuts the database down, with a 60 s watchdog. Three runs, all finished in 61 to 66 ms: 180 rows, 90 after the delete, no worker error, no hang. So whatever those locks are, a thread that touches every row and shuts the database down is not blocked by them.

What I did not do: identify the lock. The report names no class or allocation site. I did not walk Derby's cache or lock structures, did not rerun the probe to see whether the same 5 appear each time, and did not check whether the lock is released on a path the detector does not see (a `Condition.await` release, for instance). So this is either a Derby lock held by a dead thread that nothing later needs, or a detector false positive, and I cannot say which. No issue filed: there is nothing measurable to put in one yet. What it would take: a way to name the held lock (an owner class or the acquiring stack) in the report, or a heap walk after the run.

Also in the log, as FACT-tier output: an InterruptedException swallowed at `org.apache.derby.impl.services.locks.ActiveLock.waitForGrant:121` (neither rethrown nor restored), reported by InterruptMonitor and InterruptSwallowingDetector, plus PROMPT-tier AtomicityValidator and SharedCollectionDetector reports. These were read, not traced.

## What this says

- Neither database lost a row or returned a wrong one.
- The one confirmed defect is in async-test-lib, found because a library's object had a degenerate `toString()`: libraries' own objects are an input the detectors have not been exercised on.
- A VERDICT report is not always actionable from the output alone: a lock report with no class name could not be followed up.

## Not verified

- One run of each probe, JDK 27 only, 1.15.0 only. The 5-lock count is from a single run.
- Whether the Derby locks are a Derby defect, a benign hold, or a detector false positive.
- That `mapLabel` or other detectors have the same null hazard.
