# r2dbc-pool 1.0.2: two defects strand a pool slot for good (a cancelled close(), a synchronous throw while validating); not reported upstream

Build: `io.r2dbc:r2dbc-pool` 1.0.2.RELEASE (latest on Maven Central, lastUpdated 2024-10-17) with `r2dbc-h2` 1.1.0.RELEASE, H2 2.5.252, `reactor-core` 3.9.0 and `reactor-pool` 1.3.0 (latest, lastUpdated 2026-11-19; pool 1.0.2 declares 1.0.8, the probe overrides it), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13.1, Windows 11, 16 cores. Probe: [probes/r2dbcpool](../probes/r2dbcpool). Agent: `includes=com.example;io.r2dbc.pool;reactor.pool`, default and with `-Pfc` (`fields=true;collections=true`).

Picked for severity: the pool behind Spring Data R2DBC and Spring Boot's `spring.r2dbc.pool`; a slot that is never returned shrinks the pool by one for the life of the process, and at `maxSize` slots lost every acquire waits until `maxAcquireTime`, or forever when none is set.

## Result

Two confirmed defects, each reproduced agent-free, in the async-test-lib tests, and removed by a patch. Everything else I exercised was clean.

| Probe | Setup | Result |
|---|---|---|
| `Stress A` | maxSize 4, 16 threads x 500 acquire, query, release | 8,000 of 8,000, 0 connections owned twice, acquired=0 at the end |
| `Stress B` | maxSize 3, 16 threads x 300 acquires cancelled at random 0 to 400 us | 460 and 483 delivered, about 4,300 cancelled, 0 owned twice, acquired=0, then 3 of 3 acquirable at once |
| `Stress B2` | the same with `maxAcquireTime` 3 ms | 0 owned twice, acquired=0, 3 of 3 acquirable; the timeout error reaches `Operators.onErrorDropped` and is logged at ERROR (known, #216) |
| `Stress C` | 60 rounds: 2 held, 6 pending, `dispose()` racing the two `close()` calls | 0 hangs, all 6 pending acquires completed (`PoolShutdownException`, or a connection when the release won the race); see the reactor-pool note below |
| `Stress K` | `dispose()` first, then `close()` of the two held | both physical connections closed, acquire after dispose fails with `PoolShutdownException` |
| `Stress D` | maxIdleTime 15 ms, background eviction 5 ms, minIdle 2, 16 threads x 100 | 1,600 of 1,600 usable connections, 0 errors |
| `Stress E` | 16 threads x 200 begin, insert, then commit or close without commit | 1,600 commits, 1,600 rows (the rolled-back inserts are gone), auto-commit true afterwards |
| `Stress L` | `warmup()` called concurrently with acquire and release, maxSize 4, minIdle 3 | allocated never above 4, allocated = idle + acquired once quiet; after 500 ms allocated is 0 (maxIdleTime evicts below minIdle: known, #224 and #200) |
| `Stress F` | the same `close()` Mono subscribed twice | `preRelease` ran twice, the second time on a connection borrower 2 held (read in PR #237, commit 1: "release exactly once") |
| `Stress G` | maxSize 1, begin, `close()` cancelled 10 ms into a 50 ms rollback | **slot lost**, 3 of 3 rounds (defect 1) |
| `Stress J` | maxSize 1, `validationQuery`, driver `createStatement` throws synchronously | **slot lost**, acquire never completes (defect 2) |
| `Stress H` | plain H2, 16 threads x 300, `close()` cancelled at random 0 to 150 us | 4,800 cancelled closes, acquired=0: no slot was lost; I infer H2's release finishes before the cancel lands, which is why the proxy with a 50 ms rollback is needed |

No `catch (InterruptedException)` exists in r2dbc-pool 1.0.2 or reactor-pool 1.3.0 (grepped the source jars), so the interrupt recipe found nothing.

### Defect 1: a cancelled `close()` strands the slot (high)

`PooledConnection` builds `close()` as `cleanup.doOnSubscribe(closed = true).then(ref.release())`. Once the cleanup has been subscribed, `closed` is true, and a cancel during the cleanup (the rollback of an open transaction, `preRelease`, `Lifecycle.preRelease`) drops the `then`: `ref.release()` never runs and nothing invalidates the ref. The connection stays acquired for good, and `close()` cannot be retried because `assertNotClosed` now throws `IllegalStateException` (the same check as #221).

`Stress G` (a proxy that delays `rollbackTransaction` by 50 ms, the shape of a rollback over a network): `begin`, `close().subscribe()`, dispose after 10 ms, wait 150 ms. Unpatched, 3 of 3 rounds: `acquired=1`, the second `close()` throws, and the next `create()` waits out its 1 s timeout. `CancelledCloseTest` (4 threads x 5 bodies): 20 of 20 slots lost with the agent off, default and `-Pfc`.

Patch: [patch/cancelled-close.diff](../probes/r2dbcpool/patch/cancelled-close.diff) (one line: `.doOnCancel(() -> { if (this.closed) ref.invalidate().subscribe(); })` after the `then`, since the state of the connection is unknown). Patched `Stress G`: the next `create()` succeeds, 0 of 3 slots lost.

Not verified: a real network driver (r2dbc-postgresql, r2dbc-mysql); Spring's transaction cleanup being the caller that cancels. Related, not the same: #219 (leak with spring-tx on cancel, root cause not stated), #198 (closed), #234 (a release that never returns) and PR #238 (draft, `maxReleaseTime`, whose bound cancels a release; I did not read its diff).

### Defect 2: a synchronous throw from the driver during acquisition strands the slot (medium, driver dependent)

`ConnectionPool.create()` runs `prepareConnection` inside the `flatMap` lambda. Its `onErrorResume(... ref.invalidate())` covers an error signal but not an exception thrown while the Mono is assembled: `getValidConnection` calls `allocateValidation.apply(connection)` at assembly, and with a `validationQuery` that runs `connection.createStatement(...)` (with the default validation depth it runs `connection.validate(depth)`; `Lifecycle.postAllocate()` is also called at assembly). A driver that throws from those (a closed connection is the natural case) skips the invalidate, so the ref is never released.

`Stress J` (`maxSize(1)`, `validationQuery("select 1")`, a proxy whose `createStatement` throws `IllegalStateException` after the connection "died"): `create()` returns no signal at all (the default `acquireRetry(1)` re-acquires, and waits for the leaked permit; there is no default `maxAcquireTime`), `acquired=1` and stays 1 after the connection recovers, and the next `create()` times out. `SyncThrowTest` (`maxAcquireTime` 1 s): 20 of 20 slots lost, agent off, default and `-Pfc`.

Patch: [patch/sync-throw.diff](../probes/r2dbcpool/patch/sync-throw.diff) (`Mono.defer` around the validation and `postAllocate`). Patched `Stress J`: the acquire fails at once with `IllegalStateException`, acquired=0, and the later acquire works.

Not verified: which real drivers throw synchronously from `createStatement`, `validate` or `postAllocate` (the SPI does not forbid it; I did not read the driver sources); `validate` and `postAllocate` were covered by the patch but only `createStatement` was run.

### reactor-pool 1.3.0: `unexpected decrement below 0` (low)

`SimpleDequePool.decrementIdle` prints `unexpected decrement below 0` to `System.err` when a release races `disposeLater()`: 4 lines in one `Stress C` run and 14 in another (60 rounds each). Read: `maybeRecycleAndDrain` offers the slot to the idle queue and increments the idle count afterwards, so a concurrent dispose can poll the slot and decrement first. The counters are 0 at the end (`Stress K` and `C` show idle=0). Cosmetic, one stderr line per race. Not reported upstream as far as `gh search` shows (no issue contains that text; #80, the closed dispose race, is the neighbour).

## Upstream search

`gh issue list` and `gh search` on r2dbc/r2dbc-pool and reactor/reactor-pool, read-only, 2026-12-06. Neither defect is filed. Known and adjacent: #233 (a transaction survives a failed begin, commit or rollback; PRs #235, #236 open), #211 (a cancelled acquire releases a connection still in use; PR #237 open), #221 (`close()` not idempotent), #232 and #234 (a release or destroy that never completes, PR #238 draft), #224 and #200 (minIdle not kept), #216 (dropped timeout error). PR #237 states the cancel rules for the acquire side only.

Reported upstream on 2026-12-07 as [r2dbc/r2dbc-pool#239](https://github.com/r2dbc/r2dbc-pool/issues/239) and [r2dbc/r2dbc-pool#240](https://github.com/r2dbc/r2dbc-pool/issues/240), see [the upstream reports list](../upstream-reports.md).

## async-test-lib

`ExclusiveTest` (8 workers x 100, shared pool of 4), `CancelledCloseTest` and `SyncThrowTest` (4 workers x 5, a pool of one per body), all `detectAll = true`.

| Agent | Result | Reported |
|---|---|---|
| off | 800 of 800 exclusive; 20 of 20 slots lost in each defect test | nothing |
| default | the same | nothing |
| `fields=true;collections=true` | the same | `AtomicityValidator` PROMPT in `ExclusiveTest` on `reactor.pool.AbstractPool$Borrower.pendingAcquireStart` (a per-call object, the #1871 shape; also reported as a TOCTOU) and on `AbstractPool.lastInteractionTimestamp` (a plain timestamp written by 8 threads, read only for metrics); nothing for either stranded slot |

The library did not detect either defect in any configuration, so detection draft `r2dbcpool-issue-1.md` is filed (P4 idea). The two PROMPTs are benign fields of a work-in-progress drain loop in reactor-pool, comment draft `r2dbcpool-comment-on-1952.md`, plus a one-line `r2dbcpool-comment-on-1871.md`. Test times were not recorded. Main was not run.

## Running it

```bash
cd async-findings/probes/r2dbcpool
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -cp "$CP" com.example.Stress G 3 0       # defect 1: A B B2 C D E F G H I J K L take [threads] [per]
java -cp "$CP" com.example.Stress J 1 0       # defect 2
mvn -B test                                    # add -Dprobe.agent= for no agent, -Pfc for fields=true;collections=true
```

To run the patched control, apply the diffs to the r2dbc-pool 1.0.2.RELEASE sources jar, compile the two classes into a directory and put it before `target/classes` on the classpath.

## Not verified

- A real network driver for either defect; Spring's transaction manager as the cancelling caller.
- `Connection.validate(depth)` and `Lifecycle.postAllocate()` throwing synchronously (patched, not run).
- Why the default agent has nothing to report (nothing in the stranded slots is a race), JDK 25, Linux, async-test-lib main.
