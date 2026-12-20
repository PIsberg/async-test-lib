# Phase 28: misused synchronizers, executors and JDK services

Part of the [Detector Catalog](../DETECTOR_CATALOG.md).

Detectors for JDK concurrency classes used in a way that compiles, passes a sequential test and does
not do what it says. Each is backed by a pair in `DetectorAccuracyEvalTest` and the corpus lanes: the
buggy shape fires, the correct twin stays silent.

### 164. Intrinsic Monitor On Synchronizer
* **Severity**: `HIGH` (the lock bypassed, or a monitor call that throws), `MEDIUM` (only the monitor seen)
* **Trust tier**: **fact**: the JVM is asked whether the thread holds the monitor, or the agent saw the entry, so the evidence class is `OBSERVED`.
* **Description**: Detects the intrinsic monitor of a `java.util.concurrent` synchronizer used instead of its own API (#2231). Every object has a monitor, so `synchronized (lock)` compiles; it takes the `ReentrantLock` object's monitor and leaves the lock free. `bypassedLock` is one `Lock`, `ReadWriteLock`, `StampedLock` or `Condition` used both ways in a run. `unheldMonitorCall` is `wait`, `notify` or `notifyAll` on a synchronizer whose monitor the thread does not hold, which throws `IllegalMonitorStateException` however firmly its lock is held. `monitorOnSynchronizer` is the monitor alone, on those types or a `Semaphore`, `CountDownLatch`, `CyclicBarrier`, `Phaser` or `Exchanger`.
* **Not reported**: a lock class of your own, which rightly guards its state with `synchronized (this)`, a subclass of a JDK synchronizer, and the atomics: `synchronized (done) { while (!done.get()) done.wait(); }` on an `AtomicBoolean` is correct code.
* **With the agent**: nothing needs recording. `collections=true` sees a `synchronized` block whose monitor is read from an instance field, every `wait`, `notify` and `notifyAll`, and the lock and condition calls; `fields=true` adds blocks on a static field, a local or a parameter. A `Semaphore`, latch, barrier, phaser or exchanger is judged by its monitor alone.
* **Buggy Code**:
  ```java
  void reserve() { lock.lock(); try { units--; } finally { lock.unlock(); } }
  void restock() { synchronized (lock) { units++; } }    // the lock's monitor, not the lock
  ```
* **Fixed Code**:
  ```java
  void restock() { lock.lock(); try { units++; } finally { lock.unlock(); } }
  ```
* **Detect** (without the agent):
  ```java
  var d = AsyncTestContext.intrinsicMonitorOnSynchronizerDetector();
  synchronized (lock) { d.recordMonitorEnter(lock, "stock"); units++; }
  lock.lock(); d.recordApiUse(lock, "stock");
  ```
