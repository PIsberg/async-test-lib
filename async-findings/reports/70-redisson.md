# Redisson 4.8.0: a distributed lock and semaphore held against jedis-mock

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1, Windows. redisson 4.8.0 and com.github.fppt:jedis-mock 1.1.21 (a pure-Java, in-process RESP server used in place of a real Redis), from Maven Central metadata, read 2026-12-04. Probe `redisson/`, agent `fields=true;collections=true`, `includes=com.example;org.redisson`, license mock mode.

Picked for severity: Redisson's `RLock` is the most common way a Java service does distributed mutual exclusion; a lost lock or a semaphore that let in too many holders would be high or critical for anything built on it.

## Redisson: held

`Plain.java` (no async-test-lib): N threads race a shared `RLock` around a plain (non-atomic) `int` field, and separately race an `RSemaphore` sized to 2 permits, released together on a barrier.

| Writers | Rounds | Lock: overlap inside the critical section | Lock: final count wrong | Semaphore: more than 2 holders at once |
|---|---|---|---|---|
| 1 (control) | 10 | 0 | 0 | 0 |
| 4 | 30 | 0 | 0 | 0 |
| 8 | 30 | 0 | 0 | 0 |

`LockProbeTest` (`@AsyncTest`, 6 threads, 100 rounds, one shared `RLock`): the plain counter it guards ended at exactly 100.

## Lease expiry: works as the watchdog contract documents

`Lease.java`: one thread holds a lock through an 800ms critical section while a second thread tries the same lock 400ms in.

| Lease | Rounds | Rounds where both threads were inside at once |
|---|---|---|
| explicit 200ms lease (`lock(200, MILLISECONDS)`), no watchdog | 10 | 10 of 10 |
| no explicit lease (Redisson's watchdog renews it) | 10 | 0 of 10 |

This is the documented trade-off, not a defect: an explicit lease disables Redisson's own renewal, so a critical section that outlives the lease loses its lock to anyone else waiting, same as any lease-based distributed lock (Redisson's own docs warn against passing a `leaseTime` for exactly this reason: use the default so the watchdog extends it, or keep the critical section inside the lease).

## async-test-lib

No new defect against Redisson's lock and semaphore logic. Two VERDICT-tier findings on `LockProbeTest`, both read as artifacts of jedis-mock rather than a Redisson defect, not confirmed further:

- `SemaphoreMisuseDetector` (VERDICT): internal `java.util.concurrent.Semaphore`s (Redisson's Netty connection-pool permits) acquired but not yet released at the snapshot `@AfterAll` takes, consistent with pooled connections still checked out while the client is open, not a leak observed over the run's lifetime.
- `CompletableFutureCompletionLeakDetector` (VERDICT): 222 pending futures created in `PubSubConnectionEntry.subscribe`. `RLock`'s unlock-wait path subscribes to a Redisson-specific pub/sub channel; jedis-mock's own README describes support for Redis keyspace-notification channels, not a general pub/sub implementation, so a subscribe to Redisson's own channel name plausibly never completes against this mock. This would need a real Redis (or a fuller mock) to tell apart from a genuine Redisson leak.
- `InterruptSwallowingDetector` / `InterruptMonitor` (FACT): `RedissonLock.lock:132` catches `InterruptedException` without rethrowing or restoring the flag. `Lock.lock()` is specified by the JDK to not respond to interrupts, so a `Lock` implementation absorbing it inside `lock()` (as opposed to `lockInterruptibly()`) matches the interface contract; not examined against Redisson's own interruptible-lock API.
- `AtomicNonAtomicUpdateDetector` (PROMPT): three `java.util.concurrent.atomic.Atomic*` fields with unlocked check-then-update sequences inside Redisson/Netty internals, not examined.

## Not verified

- A real Redis or Redis Cluster; jedis-mock only.
- Redisson's cluster/sentinel modes, `RReadWriteLock`, `RFencedLock`, and whether a lock holder can keep acting after its lease silently expired (the lease-expiry result above shows two threads can be inside at once; it does not show what either did with that window).
- Network partitions and reconnection.

## Also this iteration

#1793 (iteration 69) and #1786 (the virtual-thread-carrier issue filed in iteration 67) were still open at the start of this iteration; #1786 may already be fixed by a same-day PR from another session (title: "fix(runner): a spinning test no longer makes later tests time out"), not confirmed here.
