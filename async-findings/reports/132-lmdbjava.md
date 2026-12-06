# lmdbjava 0.9.3: Env.close() can run the native close twice under concurrent calls (2 of 90,000 Envs in plain runs, 10 of 60,000 under @AsyncTest; patch removes it); known upstream in part

Build: `org.lmdbjava:lmdbjava` 0.9.3 (latest on Maven Central, lastUpdated 2026-02-06) with its bundled native LMDB, async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores, run with `--add-opens java.base/java.nio` and `java.base/sun.nio.ch`. Probe: [probes/lmdbjava](../probes/lmdbjava). Agent: `includes=com.example;org.lmdbjava`, alone and with `fields=true;collections=true`.

Picked for severity: an embedded key-value store that every thread of a service shares; a double native close frees the environment twice, and Env.close() is the one lmdbjava method whose Javadoc promises it is safe to repeat ("Will silently return if already closed or never opened").

## Result

One defect, one unsupported use that crashes the JVM, the rest clean.

| Probe | Setup | Result |
|---|---|---|
| `LmdbTest.counter` | 8 threads x 100 read-modify-write of one key in a write txn | stored 800 of 800 commits, 3 runs |
| `LmdbTest.snapshots` | 1 in 3 threads writes keys 1 and 2 with one value in one txn, the rest read both in a read txn; 8 threads x 200 | 1,000 reads, 0 torn |
| `LmdbTest.dbiOpen` | 8 threads x 20 `openDbi(name, MDB_CREATE)` + put + get on names shared by several threads | 0 errors, 0 wrong values |
| `LmdbTest.cursors` | 6 of 8 threads walk the whole DB with `iterate(txn)` while 2 insert; 8 threads x 100 | 600 walks, 0 out-of-order keys, 0 exceptions |
| `ReadersFull` | 300 threads hold a read txn at once, maxReaders 126, 5 rounds | 174 to 175 `ReadersFullException` per round, 0 other, 200 sequential txns afterwards all open |
| `CloseRaceCount` | 8 threads call `Env.close()` on one Env released by a barrier, 30,000 Envs; a proxy on `Library.LIB` counts `mdb_env_close` per Env and forwards only the first | **2 of 90,000 Envs reached `mdb_env_close` more than once** (3 runs of 30,000: 1, 1, 0) |
| `CloseRaceCount` patched | same, with `closed` volatile and `close()` synchronized ([Env-close.patch](../probes/lmdbjava/Env-close.patch)) | 0 of 60,000 (2 runs) |
| `CloseRace` | same race, no proxy, 8 threads x 3,000 Envs and 2 threads x 500, on JDK 27 (see the trap below) | no crash, no exception: the second native close, expected about once per 45,000 Envs, was not seen to fail |
| `ResizeRace` | 6 threads loop `txnRead` + `get` while one thread calls `Env.setMapSize` every 2 ms | JVM dies with EXCEPTION_ACCESS_VIOLATION in the native lmdb dll within about 1 s, 3 of 3 runs on JDK 21 (4 of 4 more on JDK 27); control without `setMapSize`: 85,205,746 reads, 0 wrong, 10 s |

The defect: `Env.close()` (Env.java line 119 in 0.9.3) is `if (closed) return; closed = true; LIB.mdb_env_close(ptr);` on a plain `boolean`. Two threads can both read `false`, so both call `mdb_env_close`, which frees the environment; the C docs say the handle "must not be used again after this call". In the runs above the second native call was swallowed by the proxy, so the actual outcome of a double free was not observed. The `closed` field is also read without a barrier by `txn()`, `stat()`, `info()`, `sync()` and every `checkNotClosed()`. Patch: `private volatile boolean closed;` and `public synchronized void close()`; 0 of 60,000 afterwards.

The `setMapSize` crash is the LMDB C restriction (resize only with no active transaction in the process). lmdbjava's Javadoc for `Env.setMapSize` says only "Set the size of the data memory map", and the library tracks no open transactions, so it cannot refuse. A documentation gap, not a code defect; I did not claim more.

## Upstream search

Read-only, with `gh` against lmdbjava/lmdbjava. [#279](https://github.com/lmdbjava/lmdbjava/issues/279) (open) covers closing an Env while transactions or cursors are open (SIGSEGV), and a maintainer comment there says "`closed` should be `volatile`"; PR #293 (open, last update 2026-08-14) adds an opt-in `setSafeClose()` counter. Main on 2026-12-06 still has the plain `boolean` and the unsynchronized `close()`. I found no issue naming two concurrent `close()` calls reaching the native close twice, none for `setMapSize` with active readers, and no issue about the Java 21 virtual-thread and ThreadLocal buffer pool beyond #284 and #286 (both closed). Known upstream: partly yes (volatile), the double native close from concurrent `close()` no.

## async-test-lib

`org.lmdbjava.CloseTest`: 8 workers x 15,000 rounds, each round calls `close()` on a fresh Env; `detectAll = true`; the same counting proxy; JDK 21.0.13.1 (checked in the surefire XML).

| Agent | Double native closes | Reported |
|---|---|---|
| `-Dasynctest.agent=off` | 0 | nothing |
| default `-javaagent` | 0 | nothing |
| default, no `-javaagent` (self-attach, the "off" of reports 08-22) | 7 | `AtomicityValidator` PROMPT: `Env.closed` mixed read/write compound access across 8 threads, and a TOCTOU window on `Env.closed` |
| `fields=true;collections=true` | 3 | the same two lines on `Env.closed` |

The library named the exact field in the two configurations that feed field accesses. The default `-javaagent` run reported nothing, which matches the changelog's split between default and fields mode; I did not check whether that is by design, so no issue is drafted. The two silent configurations also had 0 hits in their run, so this run cannot tell "not fed" from "no race"; the report is structural (it fires on the access pattern), not proof of a lost race. In `LmdbTest` the default agent reported `CursorIterable$KeyVal.k` and `.v` as "written by 6 threads with no lock": each thread owns its own `CursorIterable`, the shape of #1871; a comment is drafted. A `CloseTest` with 1,500 Envs open at once fails on Windows with `TlsFullException` (about 1,000 TLS keys per process, one per open Env), so the rounds create each Env lazily and delete the directory three rounds later.

## Running it

```bash
cd async-findings/probes/lmdbjava
JAVA_HOME="C:/Program Files/Java/jdk-21.0.13.1"   # the default java here is 27
mvn -B -q compile test-compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
OPENS="--add-opens=java.base/java.nio=ALL-UNNAMED --add-opens=java.base/sun.nio.ch=ALL-UNNAMED --add-exports=java.base/sun.nio.ch=ALL-UNNAMED"
CP="target/test-classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java $OPENS -Drounds=30000 -Dthreads=8 -cp "$CP" org.lmdbjava.CloseRaceCount   # about 3 min; prints envsClosedMoreThanOnce
java $OPENS -Dms=10000 -cp "$CP" com.example.ResizeRace                        # JVM segfault
mvn -B test -Dtest=CloseTest            # add -Dprobe.agent= (self-attach) or -Dprobe.agent=-Dasynctest.agent=off
mvn -B test -Dtest=LmdbTest
```

To check the patch, compile `Env-close.patch` applied to the 0.9.3 sources (`lmdbjava-0.9.3-sources.jar`) into a directory and put it first on `CP`.

## Trap

On this machine `export PATH="$JAVA_HOME/bin:$PATH"` in Git Bash does not put JDK 21 first (a path with a space is lost); `java` stayed JDK 27, and the first plain runs, `CloseRace` and the crash dump in the probe dir, ran on 27. `mvn` follows `JAVA_HOME` (JDK 21). The rows above say which JDK each used; the counts for `CloseRaceCount`, `ResizeRace` and `ReadersFull` were re-run with the full path to the JDK 21 `java.exe`. Earlier runs on JDK 27 with a counter keyed by hash code and address gave 4 and 3 of 30,000, which I do not use because a key collision could inflate them.

## Not verified

- That a second `mdb_env_close` corrupts the heap on this machine (the proxy swallowed it; 24,000 plain Envs with 8 threads on JDK 27 showed no crash), Linux and macOS, the `Env.close()` while a read transaction is open case (#279, not re-run), virtual threads, `MDB_NOTLS` read transactions shared between threads, `Env.copy` under writes, `getDbiNames` concurrency (documented as unsupported), JDK 25, upstream's `setSafeClose()` branch.
