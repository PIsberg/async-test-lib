# Phases 1 to 3: foundations

Part of the [Detector Catalog](../DETECTOR_CATALOG.md).

## Phase 1: Core (Always Enabled)

These detectors run automatically on every `@AsyncTest` without configuration.

### 1. Deadlock Detector
* **Severity**: `CRITICAL`
* **Description**: Detects circular dependencies between threads waiting on monitors or reentrant locks. Two sources, because one is not enough: `ThreadMXBean.findDeadlockedThreads()` covers platform threads, and the JVM's own JSON thread dump covers virtual ones, which the JMX query never reports and which are what `@AsyncTest` runs its workers on by default. The second source needs a JDK whose dump names the monitors each thread holds and is blocked on - measured present on 26, absent on 21 and 24. Where it is absent a clean report means the question could not be asked, and the runner says so at INFO (`runner.detector.inert`); `useVirtualThreads = false` gets the finding on any JDK. A `ReentrantLock` deadlock parks rather than blocks; JDK 25 and later name the parked thread's lock and its owner in the dump, so those cycles, and mixed monitor-and-lock ones, are reported there, and on 21 they are not (#1384). A cycle is reported to the run whose worker, or thread the run started, is in it, or to a run that had the JVM to itself; a deadlock in a parallel test is that test's, not every overlapping one's (#1385). A deadlock already present when the run started is left to whoever caused it, recognised by thread ids: thread ids only go up, so a cycle is new only when one of its threads started after the run began. A later deadlock between other unnamed virtual threads, whose names are all empty, is still reported (#1503), and the check costs no thread dump at the start of each run (#1682). A cycle that forms during the run only among threads older than it is not reported; the run's workers, and every thread it starts, are newer. The thread dump that a timed-out run prints draws the same cycles, those of virtual threads too, and where the JDK cannot see one it says so instead of reporting no deadlock (#2312).
* **Buggy Code**:
  ```java
  // Thread A
  synchronized (lockA) {
      synchronized (lockB) {
          // work
      }
  }
  // Thread B
  synchronized (lockB) {
      synchronized (lockA) {
          // work
      }
  }
  ```
* **Fixed Code**:
  ```java
  // Establish a strict global lock acquisition order (always lockA then lockB)
  synchronized (lockA) {
      synchronized (lockB) {
          // work
      }
  }
  ```

### 2. Visibility & Memory Model Detector
* **Severity**: `HIGH`
* **Description**: Reports a field whose recorded values diverged between threads within one round, which is what a stale read of a field published without a happens-before edge (missing `volatile` or memory barrier) looks like. It records values only, so a field that is meant to change, a correct `AtomicInteger` counter for one, looks the same; the finding is an observation, tier FACT since 1.12.3, not a verdict.
* **Buggy Code**:
  ```java
  class FlagHolder {
      private boolean ready = false; // Missing volatile
      
      void setReady() { ready = true; }
      void checkReady() {
          while (!ready) { /* spin */ }
      }
  }
  ```
* **Fixed Code**:
  ```java
  class FlagHolder {
      private volatile boolean ready = false; // Volatile guarantees cross-thread visibility
      
      void setReady() { ready = true; }
      void checkReady() {
          while (!ready) { Thread.onSpinWait(); }
      }
  }
  ```

## Phase 2: Advanced Concurrency Monitors

Monitors that track synchronizer usage, thread pools, and Loom (virtual threads).

### 3. Virtual Thread Carrier Pinning Detector
* **Severity**: `HIGH`
* **Description**: Flags virtual threads that block inside `synchronized` blocks or native methods, locking the underlying carrier thread.
* **Buggy Code**:
  ```java
  private final Object monitor = new Object();

  void doWork() {
      synchronized (monitor) { // Blocks the carrier thread when running under virtual threads
          Thread.sleep(Duration.ofMillis(100));
      }
  }
  ```
* **Fixed Code**:
  ```java
  private final ReentrantLock lock = new ReentrantLock();

  void doWork() {
      lock.lock(); // Virtual-thread friendly blocking
      try {
          Thread.sleep(Duration.ofMillis(100));
      } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
      } finally {
          lock.unlock();
      }
  }
  ```

### 4. Thread Pool Deadlock Detector
* **Severity**: `CRITICAL`
* **Description**: Detects tasks blocking on nested tasks submitted to the same thread-bounded executor pool (pool starvation deadlock).
* **Buggy Code**:
  ```java
  ExecutorService pool = Executors.newFixedThreadPool(2);
  
  void executeTask() throws Exception {
      pool.submit(() -> {
          // Inner task submitted to same pool
          Future<String> nested = pool.submit(() -> "data");
          return nested.get(); // deadlocks if pool is fully saturated
      }).get();
  }
  ```
* **Fixed Code**:
  ```java
  // Use separate executors for orchestrators vs worker tasks, or use asynchronous chaining
  CompletableFuture.supplyAsync(() -> "data", workerPool)
      .thenAcceptAsync(result -> process(result), orchestratorPool);
  ```

### 5. Lock Leak Detector
* **Severity**: `HIGH`
* **Description**: Flags locks acquired but not guaranteed to be released on all execution paths. The recorded acquire and release counts are a FACT; for a `ReentrantLock` the lock is also asked at analysis, and a counted leak it still holds for a holder that has ended or waits idle in its pool is a VERDICT (#837). A holder still running keeps the counted grade, since it may yet release, and so does a holder the lock names only ambiguously: an unnamed virtual thread, a name another live thread shares, or a thread that never recorded against the lock (#843). A hold is timed from a thread's outermost acquire to the release that ends it (#1505), and a `ReentrantLock` that counts one hold at a recorded acquire starts a new one there, so a release that was never recorded does not leave every later hold of that thread untimed (#1511). When a round times out, the holds that threads still running opened in that round are not counted as potential leaks: the runner stopped them, often inside a `try` whose `finally` would have released the lock. A line of thread activity says how many were left out, and the lock is still listed as held. A thread that ended holding a lock still leaked it, and so did a live one whose hold dates from an earlier round that completed (#1849). With the agent, an `accessed at: held since` line names the acquire that opened each hold still open (#1828); a lock taken through a method reference such as `lock::lock` has no line and gets none, and neither does a hold the test also records by hand, since the hand-made record replaces the woven one.
* **Buggy Code**:
  ```java
  void doLockedWork() {
      lock.lock();
      doSomethingThatMightThrow(); // If throws, lock is leaked forever
      lock.unlock();
  }
  ```
* **Fixed Code**:
  ```java
  void doLockedWork() {
      lock.lock();
      try {
          doSomethingThatMightThrow();
      } finally {
          lock.unlock(); // Guaranteed to release
      }
  }
  ```

## Phase 3: Behavioral & Runtime Hygiene

Detectors that observe unsafe usages of JDK classes and concurrent collections.

### 6. ThreadLocal Leak Detector
* **Severity**: `MEDIUM`
* **Description**: Detects `ThreadLocal` variables set during execution but not cleaned up, causing memory leaks in recycled thread pools. Cleanup is judged per thread and per round, because a value lives in one thread's map: a `remove()` recorded on one thread does not clear another thread's value, and one recorded in an earlier round does not clear a later round's. The accumulation line counts only values a thread still holds, so a thread that removed every `ThreadLocal` it set is not reported for retaining them. With `collections=true` (#995) the agent weaves `ThreadLocal.get`, `set` and `remove` and marks where each pooled task a woven `submit` hands over starts and ends, and reports contamination rather than absence: a task that reads a value an earlier task on the same pooled thread set and never removed. Only a `ThreadLocal` two tasks on one thread both set counts as per-task state; one set once per thread and reused (a formatter, a buffer, Jackson's `BufferRecycler`) is the per-thread cache idiom and is not reported. The finding then names the `set` that left the value (#1828).
* **Buggy Code**:
  ```java
  private static final ThreadLocal<UserContext> CTX = new ThreadLocal<>();
  
  void process(UserContext context) {
      CTX.set(context);
      executeBusinessLogic();
      // Context left in thread local
  }
  ```
* **Fixed Code**:
  ```java
  private static final ThreadLocal<UserContext> CTX = new ThreadLocal<>();
  
  void process(UserContext context) {
      CTX.set(context);
      try {
          executeBusinessLogic();
      } finally {
          CTX.remove(); // Clean up thread local context
      }
  }
  ```

### 7. Non-Atomic Update on Concurrent Collections
* **Severity**: `HIGH`
* **Description**: Flags check-then-act operations on `ConcurrentHashMap` that bypass its thread-safety guarantees.
* **Buggy Code**:
  ```java
  ConcurrentHashMap<String, List<String>> map = new ConcurrentHashMap<>();
  
  void addValue(String key, String val) {
      if (!map.containsKey(key)) { // Race condition: multiple threads can enter block
          map.put(key, new ArrayList<>());
      }
      map.get(key).add(val);
  }
  ```
* **Fixed Code**:
  ```java
  ConcurrentHashMap<String, List<String>> map = new ConcurrentHashMap<>();
  
  void addValue(String key, String val) {
      // Use atomic computeIfAbsent
      map.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>()).add(val);
  }
  ```

## Phase 1 (cont.): Core Concurrency

### 8. Livelock Detector
* **Severity**: `CRITICAL`
* **Description**: Says what each worker was doing when its round timed out. A body that does not finish is the one thing that can show a livelock, so the runner marks workers in and out of the body and, when a round times out and before it interrupts anyone, samples those still inside through `Thread.getState()`, which answers for virtual threads too: RUNNABLE in any sample is a **livelock candidate** (a spin, a retry that never succeeds, a long computation), unless its CPU time stood still over the 50 ms window (under 2 ms) and is still unmoved (under 2 ms) when it is looked at again 200 ms later, which is **no progress**: a thread waiting in the kernel such as a `Selector.select()` (#1960), or for another thread's class initialisation. The second look is there because a coarse clock reads a spinner that got less than a tick on a loaded machine as still (#2145); a look cut short by an interrupt leaves the worker a candidate. Only a platform worker can be excused this way: a virtual worker's CPU time cannot be read, so a virtual worker in `Selector.select()` is still a candidate. Every sample BLOCKED or WAITING is **starvation** (unless the worker is in a cycle `DeadlockDetector` reports, which is that detector's finding when both are enabled, #1387), and anything else, such as a retry loop asleep in `TIMED_WAITING`, is **no progress**. A round that finishes is never reported, and the only threshold is the `timeoutMs` the test chose. A body that wants to sample its peers can still call `captureSnapshot()`, whose rules are thresholds over `ThreadMXBean.dumpAllThreads`: every recent snapshot BLOCKED or WAITING with flat CPU time is starvation, and flat CPU time with the same state first and last is no progress. The rule that read five state changes in ten snapshots as a livelock is gone: a correct `SynchronousQueue` hand-off sampled by a watcher tripped it in 12 of 50 runs (#1180). See issues #362, #367 and #373.
* **Buggy Code**:
  ```java
  // Two threads politely "back off" forever, never making progress
  while (!tryAcquire(resource)) {
      yieldToOther();     // both threads keep yielding to each other
      Thread.onSpinWait();
  }
  ```
* **Fixed Code**:
  ```java
  // Randomized backoff breaks the symmetry so one thread eventually wins
  Random jitter = ThreadLocalRandom.current();
  while (!tryAcquire(resource)) {
      Thread.sleep(jitter.nextInt(1, 10));
  }
  ```
