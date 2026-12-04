# Netty 4.2.21.Final: DefaultPromise listeners under @AsyncTest

**Verdict:** no invariant violated. One detector finding, probably a false positive: the listener list changes hands through the promise's monitor, which the detector does not treat as an ownership hand-off. Not verified by a control.

## How @AsyncTest was used

Probe: `async-findings/probes/netty/src/test/java/com/example/NettyPromiseRaceProbeTest.java`.

- Promise: one `DefaultPromise<Integer>` on `ImmediateEventExecutor`, created in `@BeforeEach`, so listeners run on the thread that completes the promise.
- Body: `promise.addListener(f -> notified++)`, `added++`, then `if (promise.trySuccess(1)) wins++`. Every thread races both the listener add and the completion.
- `@AfterEach`: `wins == 1` (exactly one completion wins) and `notified == added` (every listener runs once).
- Annotation: `@AsyncTest(threads = 6, invocations = 300, detectAll = true)`.
- Agent: `includes=com.example;io.netty`.

## Output

The test passed in 2.78 s, so both invariants held. The detector output:

```
ATOMICITY VIOLATIONS DETECTED:

Unsafe compound field accesses:
  - io.netty.util.concurrent.DefaultFutureListeners.size: mixed read/write compound access across 4 threads
  - io.netty.util.concurrent.DefaultFutureListeners.listeners: mixed read/write compound access across 5 threads

TOCTOU windows:
  - io.netty.util.concurrent.DefaultFutureListeners.listeners: state changed between check/use windows on 5 threads
  - io.netty.util.concurrent.DefaultFutureListeners.size: state changed between check/use windows on 4 threads

Fix: synchronize the full compound operation or use CAS-based primitives
```

## Analysis

Read from `netty-common-4.2.21.Final-sources.jar`, `io/netty/util/concurrent/DefaultPromise.java`:

- The field comment at line 70 says `listeners` is guarded by `synchronized(this)`, the promise's monitor, not by the `DefaultFutureListeners` object.
- `addListener0` adds to `this.listeners` under `synchronized (this)` (lines 617 to 621). `DefaultFutureListeners` is only ever touched through that field.
- `notifyListeners` takes the list under the lock and detaches it (line 566, `this.listeners = null`). It then calls `notifyListeners0(listeners)` outside the lock (line 573), which reads `listeners.listeners()` and `listeners.size()` (lines 594 and 595).
- After the detach, no thread can reach that list object, because `addListener0` creates a new one when `this.listeners` is null. The reads and writes after the detach are therefore not shared. The hand-off from the adding threads to the notifying thread happens through the promise's monitor.

The detector groups accesses by the `DefaultFutureListeners` receiver. It sees the adds under the promise's monitor and the notify-side reads outside any lock, and it does not know the detach is a hand-off. That is why it reports the compound and TOCTOU patterns. My reading is that this is a false positive. I have not run a control to confirm that the same hand-off shape is silent in the detector.

## Fix

- In Netty: none. The invariants held, and the source shows the detached list is not shared.
- In async-test-lib: a hand-off through another object's monitor should count as an ownership transfer, so that accesses to the detached object after the transfer are not grouped with the earlier accesses. This is a proposal and was not tested. The detector's own message names two existing mechanisms for hand-offs, `AsyncTestContext.ownershipTaken(...)` and `HappensBefore.release(...)` with `acquire(...)`. Declaring the detach that way in the probe might silence the finding. I did not try it.
- Gate for any detector change: invariant 10. A buggy subject that shares a list across threads without a detach must still report, and this Netty shape must go silent.

## Update, 2026-12-04: fixed in async-test-lib (#1814)

The false positive is confirmed and fixed. The library now remembers which object a thread loaded from a field while holding a lock, and publishes what the thread did when it lets go of the lock. When another thread takes that object out of the field under the same lock, it is ordered after all of it. On the fix branch this probe no longer reports `DefaultFutureListeners` (2 of 2 runs).

The gate from the "Fix" section holds. A reduced copy of this shape (`ListenerPromiseBean` in the agent's tests) is silent. Two broken twins are still reported:

- one reads the list but leaves it in the field;
- one adds to the list after letting go of the lock.
