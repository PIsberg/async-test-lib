# Phases 3 and 4: hygiene and resources

Part of the [Detector Catalog](../DETECTOR_CATALOG.md).

## Phase 3: Behavioral & Runtime Hygiene (cont.)

### 45. Race Condition Detector
* **Severity**: `HIGH`
* **Description**: Tracks reads and writes to the same field of the same object instance across threads and flags fields observed with concurrent read/write or write/write access from more than one thread without synchronization. A pair of accesses is synchronized when the two share a lock or the happens-before model orders them, so unlocked set-up published through a latch, a `volatile` store or `Thread.start` to writers that then share a lock is not a race; only a pair covered by neither is reported (#1500).
* **Buggy Code**:
  ```java
  class Counter {
      private int total; // no volatile, no lock

      void add(int value) { total += value; } // read-modify-write race across threads
      int get() { return total; }
  }
  ```
* **Fixed Code**:
  ```java
  class Counter {
      private final AtomicInteger total = new AtomicInteger();

      void add(int value) { total.addAndGet(value); } // atomic RMW, no lost updates
      int get() { return total.get(); }
  }
  ```

### 46. Busy-Waiting Detector
* **Severity**: `MEDIUM`
* **Description**: Tracks tight spin loops that run for more than 10,000 iterations before yielding or blocking, flagging CPU-burning polling loops that should instead park, sleep, or use a blocking primitive.
* **Buggy Code**:
  ```java
  while (!ready) {
      // tight spin - burns 100% CPU on this core until ready flips
  }
  ```
* **Fixed Code**:
  ```java
  while (!ready) {
      LockSupport.parkNanos(1_000_000); // yields the CPU between checks
  }
  ```

### 47. Atomicity Violation Detector
* **Severity**: `HIGH`
* **Description**: Tracks compound "read-check-then-act" operations bracketed by start/end markers and cross-references concurrent field accesses observed from other threads mid-operation, flagging sequences that were assumed atomic but were not. A field whose every write stores the same constant is not an atomicity finding, since such writes cannot lose an update, but when one thread sets it and another thread only reads it with no lock and no happens-before edge in between, it is reported as an unordered flag publication: the missing-`volatile` stop flag (#1053). With `fields=true`, a racy single-check cache of an `int`, `short`, `char` or `byte` (`String.hashCode()`'s shape: read the field once into a local, on a miss compute a value and store it, return the local) is not reported when every thread stored the same value and no other method reads or writes the field (#1252). A value that differs per caller is reported only from a round where two threads missed together, since a single store disagrees with nobody. The computation must take neither `this` nor the value read, so a getter call on `this` inside it, a `static`, `long` or `boolean` cache, and a loop that starts from the value read keep the finding, as do a value built from arguments or constants alone, a `try` in the method, and a miss that also calls something for its effect, such as a start-once check. An effect inside the computing call itself is not seen: two threads that both run `port = server.bind()` and store the same port draw no finding. A `volatile` field that a round only writes, a last-writer-wins status, is not reported either: a blind store makes no check, so it has no check/use window (#1296); the same field read and then written by two threads still is, and so is a plain field several threads only write, in a section of its own, unordered writes, since with no read there is no check/use window (#1300). An object written and then published through a thread-safe collection is ordered for whoever reads it back through a woven `List.get`, `Queue.peek`, `element`, for-each, or the return of a `compute`-family call, as it already was for `Map.get` and a queue take (#1294); the routes not modelled yet are listed in [attaching the agent](../agent/attaching.md). A value mutated inside `compute`, `computeIfPresent`, `computeIfAbsent` or `merge` on a `ConcurrentHashMap` is guarded by the map's per-key atomicity, which the agent models with a per-key stand-in lock, so it is not reported; the same mutation after a `get` is (#1245). A subclass that overrides none of the four is treated the same; one that overrides any of them is not (#1259). A plain array element is observed only with the agent option `arrays=true`, per element and for the first 256 indices of an array (#1250); how many accesses fell past them is counted and stated (#1262). Instance fields only for now; a `static` flag is not judged yet. With `fields=true` the agent also knows which Kotlin coroutine an access is made in (#1007), and a coroutine that reads a field, suspends, and writes it after another coroutine wrote it in between is reported as a lost update across a suspension, in the check-then-act section, once per field. That is the race two coroutines on one `runBlocking` event loop or single-threaded dispatcher make, where every rule keyed by thread sees one owner. A `Mutex` held across the suspension keeps the other writer out, so nothing is reported. A read and a write that both hold the monitor of the object the field belongs to, with every other coroutine's write between them locked too, are excused as the thread-based rules excuse a lock-guarded field, judging each pair rather than the compound operation: that is kotlinx's own event-loop `DelayedTaskQueue.timeNow`, which every `delay` touches only inside `synchronized` on the queue (#1574), and a read-modify-write split by a suspension with both halves locked separately is excused with it. A `coroutineScope`, `withContext` or `withTimeout` block counts as its caller, a `launch` or `async` child as a coroutine of its own.
* **Buggy Code**:
  ```java
  if (map.containsKey(key)) {      // read
      // another thread may remove/replace `key` right here
      Value v = map.get(key);
      map.put(key, v.increment()); // act - based on a now-stale read
  }
  ```
* **Fixed Code**:
  ```java
  map.compute(key, (k, v) -> v == null ? initial() : v.increment()); // single atomic step
  ```

### 48. Interrupt Mishandling Detector
* **Severity**: `HIGH`
* **Description**: Tracks caught `InterruptedException`s and whether the interrupt status was subsequently restored via `Thread.currentThread().interrupt()` or silently discarded, which breaks cooperative task cancellation for callers further up the stack.
* **Buggy Code**:
  ```java
  try {
      Thread.sleep(1000);
  } catch (InterruptedException e) {
      // swallowed - caller has no idea the thread was asked to stop
  }
  ```
* **Fixed Code**:
  ```java
  try {
      Thread.sleep(1000);
  } catch (InterruptedException e) {
      Thread.currentThread().interrupt(); // restore status for upstream cancellation checks
  }
  ```

## Phase 4: Infrastructure & Resource Management

### 49. Thread Leak Detector
* **Severity**: `HIGH`
* **Description**: Tracks thread creation and termination, then reports threads that were started but never joined or interrupted by test completion, or unexplained `Thread.activeCount()` growth across invocations. With the agent attached it needs no recording call: every `Thread.start` in woven code is recorded, and a started thread still alive when the run is analysed is reported (#1056). Analysis runs before the test class's `@AfterEach`, so a thread still alive then is judged again once `@AfterEach` has run, after up to 200 ms for it to finish, and reported only if it is still alive: a worker of a fixture-owned pool that teardown stops is not a leak (#1576), as an executor closed there is not (#996). In a test class that also declares `@AfterAll`, itself or on a class enclosing a `@Nested` one, which may still stop the threads of a class-scoped server or client, a thread still alive after `@AfterEach` is reported then as a `PROMPT` that never fails the test, so an `@AfterAll` that asserts on `AsyncFindings` still sees it, and is judged again once each class around the test that declares `@AfterAll` has run those methods: only what is still alive then is reported at the detector's own tier, and the failOn gate applies to it after the outermost such class, failing that class (#2080, #2086). A judgement made while an enclosing class's `@AfterAll` is still to run ends in a note saying so and gates nothing. A listener that fails on any report (`StrictModeListener`) fails on the last judgement, not on the prompt or one in between, and what is still alive then reaches listeners once per judgement, as the prompt and at the detector's tier. `AsyncTestRunner.run` has no teardown and judges at analysis.
* **Buggy Code**:
  ```java
  void startWorker() {
      Thread t = new Thread(() -> {
          while (!Thread.interrupted()) { poll(); }
      });
      t.start(); // never stored, never joined, never interrupted
  }
  ```
* **Fixed Code**:
  ```java
  private final Thread worker = new Thread(() -> {
      while (!Thread.interrupted()) { poll(); }
  });

  void startWorker() { worker.start(); }
  void stopWorker() throws InterruptedException {
      worker.interrupt();
      worker.join(); // ensures the thread actually terminates
  }
  ```

### 50. Sleep-in-Lock Detector
* **Severity**: `MEDIUM`
* **Description**: Uses stack-trace sampling to flag `Thread.sleep()` calls made while holding a monitor or `ReentrantLock`, which needlessly extends lock-hold time, worsens contention, and risks priority inversion or deadlock.
* **Buggy Code**:
  ```java
  synchronized (lock) {
      doWork();
      Thread.sleep(100); // holds the lock the entire time it sleeps
  }
  ```
* **Fixed Code**:
  ```java
  doWork();
  Thread.sleep(100); // sleep outside the critical section
  synchronized (lock) {
      doWork2();
  }
  ```

### 51. Unbounded Queue Detector
* **Severity**: `MEDIUM`
* **Description**: Flags `BlockingQueue`s created without a capacity bound (and unbounded thread-pool executors), and tracks queue-size growth beyond a configurable threshold, since unbounded growth under producer/consumer imbalance leads to `OutOfMemoryError`.
* **Buggy Code**:
  ```java
  BlockingQueue<Task> queue = new LinkedBlockingQueue<>(); // unbounded!
  executor.submit(() -> {
      while (true) { queue.put(produceTask()); } // grows without limit if consumer is slow
  });
  ```
* **Fixed Code**:
  ```java
  BlockingQueue<Task> queue = new LinkedBlockingQueue<>(1000); // bounded
  executor.submit(() -> {
      while (true) { queue.put(produceTask()); } // blocks producer once full, applying backpressure
  });
  ```

### 52. Thread Starvation Detector
* **Severity**: `MEDIUM`
* **Description**: Tracks task submission and start times per executor and reports tasks that waited excessively long before execution, indicating an undersized pool, long-running tasks monopolizing threads, or unfair scheduling.
* **Buggy Code**:
  ```java
  ExecutorService executor = Executors.newFixedThreadPool(1); // one thread, many tasks
  for (int i = 0; i < 100; i++) {
      executor.submit(() -> blockingIoCall()); // tasks pile up, later ones starve
  }
  ```
* **Fixed Code**:
  ```java
  ExecutorService executor = Executors.newFixedThreadPool(
      Runtime.getRuntime().availableProcessors() * 2); // sized for the workload
  for (int i = 0; i < 100; i++) {
      executor.submit(() -> blockingIoCall());
  }
  ```
