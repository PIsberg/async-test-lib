# Troubleshooting Guide

This guide addresses common issues, tuning parameters, and best practices when using `async-test-lib` in local environments and CI/CD pipelines.

---

## 1. Dealing with Flaky Tests

Because `async-test-lib` forces thread scheduling decisions to trigger race conditions, tests that pass in a normal JVM may occasionally fail under stress due to timing dependencies.

### Common Cause: Too Many Threads
* **Symptom**: Deadlocks are reported or CPU scheduler gets saturated, causing threads to starve.
* **Solution**: Keep thread count aligned with system capacity. The default is `10` threads. For CPU-bound workloads, do not exceed `Runtime.getRuntime().availableProcessors() * 2`.
* **Action**: Configure threads explicitly:
  ```java
  @AsyncTest(threads = 4) // Limit concurrency to avoid CPU thrashing
  void test_heavy_computation() { ... }
  ```

### Common Cause: False-Positive Livelock/Starvation Reports
* **Symptom**: Under heavy VM load, CPU scheduler delays thread execution, causing the Livelock detector to report "Starved Threads" or "No Progress".
* **Solution**: Exclude the livelock/starvation detector from highly sensitive or resource-intensive tests:
  ```java
  @AsyncTest(excludes = {DetectorType.LIVELOCKS})
  void test_io_bound_operation() { ... }
  ```

---

## 2. Adjusting Timeouts for CI/CD

Default timeouts (5,000ms) that work locally can easily trigger timeouts in resource-constrained CI/CD containers (e.g., GitHub Actions hosted runners, shared Jenkins agents) due to noisy neighbors or slower CPU allocation.

### Symptom: `Invocation round timed out` or `Test timed out after 5000ms`

`timeoutMs` is the budget for the whole run, every round, not for one round. The message says
which way it ran out (#1386):

* `the budget ran out while the run was making progress, R of N rounds completed in E ms`: the
  rounds were finishing and there were too many of them for the budget. Raise `timeoutMs` or
  lower `invocations`.
* `Possible deadlock, starvation, or visibility issue. R of N rounds completed.`: a round had well
  over the time earlier rounds took and did not finish. The cause line says how many workers
  finished and, only when it is so, that some never got past the start barrier.
* `... rounds completed; every worker still in the body was blocked or waiting with no timeout.`:
  the round would not have finished with more budget, whatever was left of it. A lock or monitor
  cycle, or a wait nothing will signal, is the usual cause (#1393).
* `About 12,345,678 field accesses were tracked during this run`, added to any of them: the agent's
  `fields=true` slows each field access down, so the test may be slow and not stuck. Name fewer
  packages in `includes=`, do less work per body, or raise `timeoutMs` (#1729).

* **Solution 1**: Scale timeouts for test runs in CI/CD using JUnit configuration properties or the `timeoutMs` attribute:
  ```java
  @AsyncTest(timeoutMs = 15000) // Increase total execution ceiling to 15 seconds
  void test_complex_flow() { ... }
  ```
* **Solution 2**: Use matrix sweeps (`threadCounts`) with shorter invocation numbers to offset total run duration:
  ```java
  @AsyncTest(threadCounts = {2, 4, 8}, invocations = 20) // Sweeps counts without high overhead
  void test_contention() { ... }
  ```

### Symptom: `runner.quiesce.incomplete` / `runner.quiesce.stuck-worker` after a timeout

After a round times out or fails, the runner interrupts its workers and waits up to
`-Dasync-test.quiesce.grace.ms` (default 2000) for them to stop before it tears down and reports.
A worker in code that ignores interrupts (a swallowed `InterruptedException`, a blocking socket
read, a monitor wait) can outlive that wait, and threads cannot be killed, so the runner reports
without it. The WARN names the worker and prints its stack; the report may be missing that
worker's last accesses.

* If the code just unwinds slowly, raise `-Dasync-test.quiesce.grace.ms`.
* If it never unwinds, the stack in the WARN is where it is stuck.

This works on virtual workers, the default, too (#1840). The thread dump a timeout prints leaves
virtual threads out (it shows only the carrier threads they run on), so with virtual workers the
`runner.quiesce.stuck-worker` line is where to find the body's own frames.

Such a worker's results cannot leak into later tests. Every run gets its own worker threads, so no thread serves
two runs, and a worker's context is per thread: when it finally unwinds, its detector writes go to
its own finished run and its `uninstall()` clears only its own thread (#1145,
`ConcurrencyRunnerTest.orphanedWorker_cannotReachTheNextRunsContext`). Platform workers are daemon
threads, so a stuck one does not keep the JVM alive either.

It can still slow later tests down or block them: see the next symptom.

### Symptom: `runner.carriers.held`, or a timeout that names an earlier test

Virtual threads run on a few real threads, the carriers (one per core by default). A virtual thread
in a spin loop, such as `while (!done) Thread.onSpinWait();`, never gives its carrier back, and an
interrupt does not stop it. If as many spin as there are carriers, no other virtual thread runs for
the rest of the JVM (#1786).

* `runner.carriers.held test=... heldBy=...` (WARN): no virtual thread could start within 500 ms, so
  this run uses platform threads.
* `No virtual thread could start within N ms because threads left by an earlier test (X) are still
  running`: the same, for a run of more than 256 threads. That is too many for platform threads, so the
  run fails with this message once its `timeoutMs` has passed and no carrier came free (#1790).
* `N virtual thread(s) left by an earlier test (X) are still running` in a timeout message: test X may
  be the cause. Look at it first.
* `No new virtual thread can start` in a timeout message: virtual threads the library did not start hold
  every carrier. Look for a spin loop in a virtual thread that this test or one before it started itself.

Fix the test named there: let its loop park (`LockSupport.parkNanos`) or end on an interrupt, or set
`useVirtualThreads = false` on it.

---

## 3. Optimizing Thread Counts & Stress Modes

### Thread Counts Selection
* **Contention Sweeps**: Use the `threadCounts` attribute instead of a single `threads` count. Concurrency bugs often surface at specific contention levels (e.g., a bug that occurs at 2 threads may not occur at 32 due to cache line synchronization).
  ```java
  @AsyncTest(threadCounts = {2, 4, 8, 16})
  void test_sweep() { ... }
  ```

### Virtual Threads Stressing
* **Exhaustion or Pinning**: When testing with Loom (`useVirtualThreads = true`), the scheduler uses carrier threads (usually matching CPU core count). Using a high `virtualThreadStressMode` (e.g., `HIGH` or `MAX`) spawns hundreds/thousands of virtual threads. This is great for finding pinning issues but can overwhelm weak CI runners.
* **Tuning Guide**:
  * **Local / High-Spec CI**: Use `virtualThreadStressMode = "MEDIUM"` (spawns 500 virtual threads).
  * **Low-Spec CI / Containerized Runs**: Use `virtualThreadStressMode = "LOW"` (spawns 100 virtual threads) or `OFF`.

---

## 6. `SecurityException: LICENSE DENIED` before any test runs

### Symptom

A run stops immediately, before a single test body executes:

```
java.lang.SecurityException: LICENSE DENIED: <reason>
  To run locally without a key: -Dlicense.mock.mode=true
  In CI (GITHUB_ACTIONS or CI env var set, no key): mock mode activates automatically.
```

### Cause

`LicenseGuard` runs once per configuration at the start of `ConcurrencyRunner.execute`, before the
`CyclicBarrier` is built. It is not reacting to anything your test did; it decided before the test
started.

Mock mode, which bypasses the check, turns itself on in exactly two situations:

* `-Dlicense.mock.mode=true` is set, or
* the run looks like CI (`GITHUB_ACTIONS` or `CI` is set in the environment) **and** no key is
  configured.

A developer machine with no key matches neither, so the gate consults the backend and can refuse.
This is why the same suite passes in CI and stops locally: CI is silently mocked, your laptop is not.

### Fix

For local development, set the flag once rather than per run:

* **Maven**: `mvn test -Dlicense.mock.mode=true`, or add it to `.mvn/jvm.config`.
* **Gradle**: `systemProperty("license.mock.mode", "true")` in your `test { }` block.
* **IDE**: add `-Dlicense.mock.mode=true` to the default JUnit run configuration, so every new test
  you create inherits it.

With a real key, pass `-Dlicense.key=<key>` and set `-Dlicense.user.email=you@example.com`.

### Why it is not simply off by default

The library is [PolyForm Noncommercial](../LICENSE); the gate is the mechanism behind that, not an
accident. It is deliberately loud rather than silently degrading, so that a run which was not
licensed never looks like a run that found no bugs.

## 7. `LICENSE: validator unavailable` warning, or `OFFLINE_*` denials

### `LICENSE: validator unavailable (...); proceeding under the grace policy`

Not an error. The licensing provider could not be consulted (outage, egress-blocked runner), and
this configuration is treated as licensed for this run. Definitive rejections (expired, revoked,
not found, wrong scope) still fail the build. If you want the build to fail on outages too, set
`-Dlicense.network.mode=strict`. If your runners can never reach the internet, use an offline
license file (`-Dlicense.file`) instead of relying on grace: see docs/LICENSING.md Part 3.

### `LICENSE DENIED: NETWORK_ERROR` with a reachable provider

The provider answered but with an error status (401/429/5xx), and this configuration has no
recorded successful validation, so grace does not apply (an erroring host could have rejected the
credentials). Check the provider's status page and your coordinates
(`keygen.account.id` / `ls.store.id`). One successful validation on the machine unlocks grace for
later outages.

### `LICENSE MISCONFIGURED: a license key was supplied but -D... was not`

A key is set but the provider ids needed to check it are not, so no one could validate it. Set the
property the message names: `keygen.account.id` and `keygen.product.id` for Keygen, `ls.store.id`
with `-Dlicense.provider=lemonsqueezy`. The ids come with your license. This fails in CI as well:
a supplied key is never auto-mocked, whichever provider is selected (#1144). To run without a key
instead, remove `license.key` or set `-Dlicense.mock.mode=true`.

### `LICENSE DENIED: OFFLINE_FILE_...` / `OFFLINE_LICENSE_...`

The offline file failed verification; the code names the reason. `OFFLINE_FILE_MALFORMED` usually
means the file was truncated or re-encoded in transit (send it as an attachment, not pasted).
`OFFLINE_FILE_SIGNATURE_INVALID` means the content does not match the signature: re-download it.
`OFFLINE_LICENSE_EXPIRED` means renewal is due; a replacement file is the whole fix.
`OFFLINE_LICENSE_SCOPE_MISMATCH` means `-Dlicense.user.email` is not on the licensed domain (or,
for `binding=exact`, is not the licensed address). A bad file never falls back to online
validation, so fixing the file is the only path.
