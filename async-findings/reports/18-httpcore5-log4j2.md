# HttpCore 5.5 pools and Log4j 2.26.1 reconfiguration: no defect; AtomicNonAtomicUpdateDetector reports atomic increments as check-then-act

**Verdict:** no library defect. HttpCore's `StrictConnPool` and `LaxConnPool` held every pool invariant, and Log4j 2 lost no event while its configuration was replaced underneath six logging threads. One async-test-lib false positive came up, reproduced by a minimal control. AtomicNonAtomicUpdateDetector reported `LaxConnPool`'s release sequence number, a counter that is read for comparison and bumped with `incrementAndGet()`, as "551 / 599 check-then-update sequences", at severity HIGH. An atomic increment does not act on an earlier read, so that sequence cannot lose an update.

## How @AsyncTest was used

**HttpCore 5.5** (`probes/httpcore5/`): `StrictConnPoolProbeTest` (`new StrictConnPool<>(2, 4, ...)`) and `LaxConnPoolProbeTest` (`new LaxConnPool<>(2, ...)`), two routes, a dummy `ModalCloseable` connection that counts how many are open.

- Body: `pool.lease(route, null, 30 s, null).get()`, assign a connection if the entry has none, release it, with one release in five as non-reusable (the connection is discarded).
- `@AfterEach`: no entry leased to two callers at once, at most 2 leased per route and 4 in total at once, 0 leased and 0 pending at the end, and at most 4 connections open at once.
- `@AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)`, agent `...;includes=com.example;org.apache.hc.core5`, async-test-lib from main `5118acadf` (PR #1588 merge).

**Log4j 2.26.1** (`probes/log4j2/`, `Log4j2ReconfigureProbeTest`): a `LoggerContext` started with a programmatic configuration whose root logger writes to a counting appender. The appender counts events it receives while stopped as rejected.

- Body: one time in 30, `ctx.setConfiguration(new CountingConfiguration(ctx))` (a new configuration with a new appender), otherwise `logger.info("event")`.
- `@AfterEach`: 0 events handed to a stopped appender, and delivered = logged.

## Output

All three tests passed. HttpCore:

```
[INFO] Tests run: 1, Failures: 0 -- in com.example.LaxConnPoolProbeTest
[INFO] Tests run: 1, Failures: 0 -- in com.example.StrictConnPoolProbeTest
[AsyncTest] AtomicNonAtomicUpdateDetector trust=PROMPT                       (LaxConnPool only)
  - Atomic@2: 599 check-then-update sequence(s): a thread read it, another thread updated it,
    then the first updated it with no lock held across its read and update
  - Atomic@1: 551 check-then-update sequence(s): ...
```

Log4j 2: passed with no detector output.

## Analysis

`LaxConnPool.PerRoutePool` (5.5 sources) has two atomics per route, which fits Atomic@1 and @2 with two routes:

- `allocated` uses a textbook CAS retry loop (`createPoolEntry`, lines 427-435: `do { prev = allocated.get(); next = ...; } while (!allocated.compareAndSet(prev, next));`).
- `releaseSeqNum` is a change counter. `lease` reads it (`final long releaseState = releaseSeqNum.get();`, line 497) and, after queueing a pending request, re-checks it (`if (releaseState != releaseSeqNum.get()) servicePendingRequest();`), so a release that raced the lease is never missed. `release` bumps it with `releaseSeqNum.incrementAndGet()` (line 538).

Controls in `probes/controls/`, each `@AsyncTest(threads = 6, invocations = 300, detectAll = true)`:

| Control | Shape | AtomicNonAtomicUpdateDetector |
|---|---|---|
| `E21CasAllocateTest` | `allocated`'s CAS loop, with `decrementAndGet` to free | silent |
| `E22SequenceNumberTest` | `releaseSeqNum`: `get()` to compare in `lease`, `incrementAndGet()` in `release` | **"Atomic@1: 1465 check-then-update sequence(s)", severity HIGH** |
| `E5CasIncrementTest` (earlier iteration, rerun on this build) | CAS-retry increment | silent |

So the signal is the sequence number. The detector pairs a thread's earlier `get()` with that thread's later `incrementAndGet()` and calls it a check-then-update. But `incrementAndGet` reads and writes in one atomic step and takes nothing from the earlier read, so no update can be lost. The same pattern (read to compare, then bump atomically) is the standard way to detect a missed release or modification, and it appears in many pools and queues.

This may also explain the unresolved AtomicNonAtomicUpdateDetector signal on commons-pool2 in [01-commons-pool2.md](01-commons-pool2.md): its statistics counters are bumped with `incrementAndGet` after the pool reads them elsewhere. Not re-tested.

## Fix

- **HttpCore, Log4j 2:** nothing needed.
- **async-test-lib (proposed, not implemented):** do not count an atomic read-modify-write (`incrementAndGet`, `getAndIncrement`, `addAndGet`, `getAndAdd`, `decrementAndGet`, the `update`/`accumulate` forms) as the update half of a check-then-update. Those forms carry no value from an earlier read. Only a plain `set`/`lazySet`, or a `compareAndSet` whose expected value came from a read that has since gone stale, can lose an update. Pin it with E22 (silent) and the existing atomic-misuse twin (still fires).
