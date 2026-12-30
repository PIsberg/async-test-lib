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

### 165. Discarded Task Future
* **Severity**: `HIGH` (a thread waited for the dropped task), `MEDIUM` (the future was kept and nobody has waited yet)
* **Trust tier**: **fact**: the pool, its queue and the future are asked, so the evidence class is `OBSERVED`.
* **Description**: Detects a future whose task a `ThreadPoolExecutor` dropped without telling anyone (#2232). When the pool and its queue are full, `DiscardPolicy` returns as if nothing had happened and `DiscardOldestPolicy` throws away the head of the queue. The future is neither completed nor cancelled, so `get()` on it never returns. A future counts as dropped when it was outside the queue of a pool not yet shut down, is still incomplete at the end, and there are more such futures than workers still running a task. `waitOnDiscardedTask` is a dropped task somebody waited for; `discardedTask` is one nobody has.
* **Not reported**: tasks `shutdownNow()` handed back, a submit to a pool already shut down, a future the caller never kept (seen with the agent), a pool class that overrides `execute` or brings its own queue class, and any other rejection handler, which may have parked the task to run later.
* **With the agent**: nothing needs recording. `submit`, `supplyAsync` and `runAsync` on a `ThreadPoolExecutor`, also behind an `Executors` wrapper, and the `get` or `join` that waits are woven. An untimed `invokeAll` that never returns because the pool dropped one of its tasks is reported too (#2240), from the tasks handed over that neither started nor are queued; its futures never reach the caller. Other callers' tasks that keep the same pool busy are no longer taken for this call's (#2244); those that arrive during the call, or run after having waited in the queue before it, can still lower the number or hide the drop. Only a plain `ThreadPoolExecutor` is followed there, not a subclass. A timed `invokeAll` cancels what did not run and returns, so it is not a finding.
* **Buggy Code**:
  ```java
  var pool = new ThreadPoolExecutor(4, 4, 0, SECONDS, new ArrayBlockingQueue<>(100),
          new ThreadPoolExecutor.DiscardPolicy());
  Row row = pool.submit(load).get();    // never returns once the pool was full
  ```
* **Fixed Code**:
  ```java
  var pool = new ThreadPoolExecutor(4, 4, 0, SECONDS, new ArrayBlockingQueue<>(100),
          new ThreadPoolExecutor.CallerRunsPolicy());   // or the default AbortPolicy, which throws
  ```
* **Detect** (without the agent):
  ```java
  var d = AsyncTestContext.discardedTaskFutureDetector();
  Future<Row> row = pool.submit(load);
  d.recordSubmitted(pool, row, "loader");
  d.recordWait(row);
  ```

### 166. Shared Service Loader
* **Severity**: `HIGH`
* **Trust tier**: **fact**: the threads and the locks they held are observed, so the evidence class is `OBSERVED`.
* **Description**: Detects one `ServiceLoader` used by several threads with no lock in common (#2235). A loader finds and instantiates providers while it is iterated and keeps them in plain fields, and its javadoc says instances are not safe for use by multiple concurrent threads. A loader cached in a static field answers two threads at once with a `ConcurrentModificationException`, a provider instantiated twice, or a provider missing.
* **Not reported**: a loader per thread or per call, a list of providers loaded once, and a loader whose every use holds its own monitor or a lock the agent saw or the test declared with `holdingLock`.
* **With the agent**: nothing needs recording. `iterator()`, which a for-each compiles to, `stream()`, `findFirst()`, `forEach()` and `reload()` are woven, and a walk through an `Iterable` variable counts too (#2239).
* **Buggy Code**:
  ```java
  static final ServiceLoader<Codec> CODECS = ServiceLoader.load(Codec.class);
  Codec find(String name) { for (Codec c : CODECS) if (c.name().equals(name)) return c; return null; }
  ```
* **Fixed Code**:
  ```java
  static final List<Codec> CODECS = List.copyOf(
          ServiceLoader.load(Codec.class).stream().map(ServiceLoader.Provider::get).toList());
  ```
* **Detect** (without the agent):
  ```java
  AsyncTestContext.sharedServiceLoaderDetector().recordAccess(CODECS, "codecs", "iterator");
  ```

### 167. Unreachable Max Pool Size
* **Severity**: `MEDIUM`
* **Trust tier**: **fact**: the pool is asked for its sizes and its queue, so the evidence class is `OBSERVED`.
* **Description**: Detects a `ThreadPoolExecutor` that keeps tasks waiting at its core size although it was given a larger maximum (#2234). The pool starts a thread beyond its core size only when its queue refuses a task, and an unbounded queue refuses none, so in `new ThreadPoolExecutor(2, 50, 60, SECONDS, new LinkedBlockingQueue<>())` the 50 is never used. With a core size of 0 the pool runs one task at a time. The configuration alone draws nothing: the finding is a task seen waiting while every thread was busy, in a pool at its core size that had never been larger. The report gives the longest backlog.
* **Not reported**: a fixed pool, a bounded queue, a pool whose threads were not all busy, a `ScheduledThreadPoolExecutor`, whose maximum is documented to have no effect, another pool class that overrides `execute`, and a queue class of your own, which may refuse a task to make the pool grow.
* **With the agent**: nothing needs recording. `execute`, `submit`, `supplyAsync` and `runAsync` on a `ThreadPoolExecutor`, also behind an `Executors` wrapper, are woven, and the pool is asked right after the call.
* **Buggy Code**:
  ```java
  var pool = new ThreadPoolExecutor(2, 50, 60, SECONDS, new LinkedBlockingQueue<>());  // two threads, always
  ```
* **Fixed Code**:
  ```java
  var pool = new ThreadPoolExecutor(2, 50, 60, SECONDS, new ArrayBlockingQueue<>(100),
          new ThreadPoolExecutor.CallerRunsPolicy());
  ```
* **Detect** (without the agent):
  ```java
  pool.submit(order);
  AsyncTestContext.unreachableMaxPoolSizeDetector().recordTaskSubmitted(pool, "orders");
  ```

### 168. Blocking Cleaner Action
* **Severity**: `MEDIUM`
* **Trust tier**: **prompt**: the block is observed on the Cleaner's own thread, so the evidence class is `OBSERVED`; whether anything else needed that Cleaner meanwhile is for you to judge.
* **Description**: Detects a `java.lang.ref.Cleaner` action that blocks the thread its Cleaner runs every action on (#2233). The actions run one after another, so one that sleeps, waits for another thread, calls a database or a remote host, or asks for a lock someone else holds keeps the memory, files and handles of every other dropped object taken. The report names the call, its place and the thread.
* **Not reported**: the same action run by `Cleanable.clean()`, which runs on its caller; a lock or monitor that was free; reading, writing or deleting a file; and a wait to enter a `synchronized` method whose holder is in unwoven code, leaves the method by throwing, or gives the monitor up in a `wait()`, since the wait is seen from the holder's woven exit (#2243).
* **With the agent**: nothing needs recording. `Cleaner.register` is woven, and so are the calls the action makes: `Thread.sleep` and `join`, `Object.wait`, `Condition.await`, `CountDownLatch.await`, `CyclicBarrier.await`, `BlockingQueue.take`, `Future.get` and `join`, `Lock.lock` on a `ReentrantLock` or `ReentrantReadWriteLock`, a `synchronized` block another thread is inside (#2237), a `synchronized` method whose monitor a thread in woven code holds (#2243), and `InetAddress` lookups, `HttpClient.send`, `Socket.connect`, socket streams, `DataSource.getConnection` and the JDBC `execute*` calls. A Cleaner runs an action only after its object was collected, so a test that never collects sees nothing: drop the object and call `System.gc()` until the action ran.
* **Buggy Code**:
  ```java
  CLEANER.register(page, () -> { flushed.await(); free(address); });  // every other page waits too
  ```
* **Fixed Code**:
  ```java
  cleanable = CLEANER.register(page, () -> free(address));
  public void close() { flushed.await(); cleanable.clean(); }          // the owner waits
  ```
* **Detect** (without the agent; the Cleaner's thread belongs to no test, so fetch the detector outside the action):
  ```java
  var detector = AsyncTestContext.blockingCleanerActionDetector();
  CLEANER.register(page, () -> { detector.recordBlockingCall("CountDownLatch.await"); flushed.await(); });
  ```

### 169. File Check Then Act
* **Severity**: `MEDIUM`
* **Trust tier**: **prompt**: the order of the calls is observed, so the evidence class is `OBSERVED`; whether the second write could differ from the first, or a reader was there to see half a file, is for you to judge.
* **Description**: Detects a file a thread wrote because of what it had found there, after another thread had written that file in between (#2034, #1975). **Stale absence**: two threads both find no file and both write it in place, so the work is done twice, one of the writes may fail because the file has appeared, and a reader can open half of it. **Lost update**: a thread reads a file, another writes it, and the first writes it back without the other's change. Each is judged per round and per path, and the report names the file and the place of the write.
* **No lock has to be known**: anything that guards the check and the write together, a monitor, a `FileLock` or one thread per file, keeps every other write out of the gap, so there is no such order to see.
* **Not reported**: an append, a `CREATE_NEW` or a copy that may not replace, which the file system decides; after an absence, a move into place; and a race whose bad order did not happen in the run.
* **With the agent**: nothing needs recording. Woven are `Files.exists`, `notExists` and `File.exists`; `readString`, `readAllBytes`, `readAllLines` and a `copy` to a stream; `write`, `writeString`, `copy`, `move`, `newOutputStream` and `newBufferedWriter`. Since #2238 so are the constructors of `FileOutputStream`, `FileWriter`, `PrintStream` and `PrintWriter` on a file, and a `FileChannel.open` that empties or claims the file, as writes; and `newInputStream`, `newBufferedReader`, `lines` and the constructors of `FileInputStream` and `FileReader` as reads. A stream or reader from `newInputStream` or `newBufferedReader` counts where it is first read (#2247); `lines` and the constructors count where they open, so one of those opened before the lock that guards its reads counts as a read before that lock: open it inside. A constructor on a file that was absent or empty, followed by a `FileChannel` lock on that file from the same thread before its next such constructor, is the lock-file idiom and counts as no write; content written to the stream under that lock is missed, since stream writes are not followed. `RandomAccessFile` and any other `FileChannel` are not, since code has to open the file before it can take the `FileLock` that makes it correct.
* **Buggy Code**:
  ```java
  if (!Files.exists(model)) { Files.copy(download(), model, REPLACE_EXISTING); }
  ```
* **Fixed Code**:
  ```java
  synchronized (this) {
      if (!Files.exists(model)) {
          Path part = Files.createTempFile(dir, "model", ".part");
          Files.copy(download(), part, REPLACE_EXISTING);
          Files.move(part, model, ATOMIC_MOVE);
      }
  }
  ```
* **Detect** (without the agent):
  ```java
  var detector = AsyncTestContext.fileCheckThenActDetector();
  if (!Files.exists(model)) { detector.recordCheckedAbsent(model); detector.recordWrite(model); Files.write(model, bytes); }
  ```

### 170. Concurrent Map Blocking Compute
* **Severity**: `HIGH` (a wait for another thread, a remote host or a database), `MEDIUM` (a local file)
* **Trust tier**: **fact**: the call is observed inside the map's own method on the calling thread's stack, so the evidence class is `OBSERVED`; whether the wait is long enough to matter is your call.
* **Description**: Detects a blocking call inside the function of `ConcurrentHashMap.computeIfAbsent`, `compute`, `computeIfPresent` or `merge` (#2325). The map locks the bin of the key while the function runs, and a bin holds other keys too: while the function fetches one entry, every write to a neighbour waits for the same service. If what the function waits for needs a key of that bin, a future whose task writes to the map for example, neither ever goes on. On JDK 21 to 23 a virtual thread also keeps its carrier, since the bin's lock is a monitor.
* **Not reported**: a map only one thread computes on; a `ConcurrentSkipListMap`, or a subclass that loads before it stores, which lock nothing; a future already complete, a free lock, a free monitor and a free permit, which do not block; a wait to enter a `synchronized` block on a virtual thread, whose waits for a monitor the JVM does not count, so set `useVirtualThreads = false` to have it looked at; and a wait to enter a `synchronized` method, which takes its monitor before any of its code runs.
* **With the agent**: nothing needs recording. The four methods are watched while they run, and so are the calls their function makes: `Thread.sleep` and `join`, `Object.wait`, `Condition.await`, `CountDownLatch.await`, `CyclicBarrier.await`, `Semaphore.acquire`, `BlockingQueue.take`, `Future.get` and `CompletableFuture.join`, a `Lock` another thread holds, a `synchronized` block another thread is in (#2345), `HttpClient.send`, sockets, DNS, JDBC, and `Files`, streams and file channels.
* **Buggy Code**:
  ```java
  rates.computeIfAbsent("EUR", currency -> client.send(request(currency), body).body());  // "USD" may wait too
  ```
* **Fixed Code**:
  ```java
  rates.computeIfAbsent("EUR", currency -> CompletableFuture.supplyAsync(() -> fetch(currency), executor)).join();
  ```
* **Detect** (without the agent; a map only one thread was recorded on is not reported):
  ```java
  var detector = AsyncTestContext.concurrentMapBlockingComputeDetector();
  detector.recordCompute(rates);
  rates.computeIfAbsent("EUR", currency -> { detector.recordBlockingCall(rates, "HttpClient.send"); return fetch(currency); });
  ```

### 171. CompletableFuture Complete Under Lock
* **Severity**: `HIGH` (the dependent took another lock, blocked, or took a held lock again), `MEDIUM` (a dependent of another class ran, and did none of that)
* **Trust tier**: **fact**: the dependent is observed running inside the completing call, on a thread the lock itself says holds it, so the evidence class is `OBSERVED`; whether the dependent will ever do more is your call.
* **Description**: Detects `CompletableFuture.complete`, `completeExceptionally`, `cancel`, `obtrudeValue` or `obtrudeException` called with a lock held when the future has synchronous dependents (#2327). Those calls run every `thenApply`, `thenAccept`, `thenRun`, `handle`, `whenComplete` and `thenCompose` function before they return. The completing code does not know who registered one, so it lends its lock to functions it cannot see. One that takes a lock of its own makes a lock order nobody chose, one that waits keeps every user of the lock waiting, and one that calls back in finds the guarded state half updated.
* **Not reported**: a `complete` after the lock was released; a dependent an executor runs on another thread (`thenAcceptAsync`); a future nobody follows; a short function of the completing class itself that takes no lock and does not wait; a lock that cannot say who holds it, such as a `StampedLock`.
* **With the agent**: nothing needs recording. The five calls are watched while a lock is held, the dependents are the functions handed to the woven stage methods, and what they do is read from the woven lock acquisitions and blocking calls.
* **Buggy Code**:
  ```java
  synchronized (this) { state = CONFIRMED; waiting.remove(id).complete("ok"); }   // thenAccept(audit::note) runs here
  ```
* **Fixed Code**:
  ```java
  CompletableFuture<String> confirmed;
  synchronized (this) { state = CONFIRMED; confirmed = waiting.remove(id); }
  confirmed.complete("ok");
  ```
* **Detect** (without the agent):
  ```java
  var detector = AsyncTestContext.completableFutureCompleteUnderLockDetector();
  confirmed.thenAccept(order -> { detector.enterDependent("audit"); detector.recordBlocking("HttpClient.send"); detector.exitDependent(); });
  synchronized (desk) { detector.enterComplete(desk); confirmed.complete("ok"); detector.exitComplete(); }
  ```

### 172. Unmodifiable View Backing Mutation
* **Severity**: `HIGH`
* **Trust tier**: **verdict**: two uses of one collection by two threads in one round, one of them a change, with no common lock and no happens-before edge the library knows of, so the evidence class is `CONTEXTUAL`. An order the library cannot see, such as one made in code nobody wove, is the way it can be wrong.
* **Description**: Detects a live view of a collection that is used by one thread while another changes the collection behind it (#2323). `Collections.unmodifiableList(list)`, `list.subList(...)` and `map.keySet()` copy nothing. "Unmodifiable" says that the holder cannot change it, not that nobody does. `SHARED_COLLECTIONS` tells collections apart by identity, so it sees a view that is only read and a list that one thread uses, and reports neither.
* **Not reported**: a copy (`List.copyOf`, `Set.copyOf`, `Map.copyOf`); a view of a collection that is safe by itself (`ConcurrentHashMap`, `CopyOnWriteArrayList`, a `Collections.synchronized*` wrapper) or of a class of your own; uses under one lock, or a use that comes after the last change; two uses of the collection itself, which are `SHARED_COLLECTIONS`' to judge.
* **With the agent**: nothing needs recording. Each woven call on a collection or map is resolved to the collection behind it by the field the JDK's view class keeps it in, so a view made before the run is known as well.
* **Buggy Code**:
  ```java
  private final List<String> items = new ArrayList<>();
  List<String> items() { return Collections.unmodifiableList(items); }   // the caller iterates while add() runs
  ```
* **Fixed Code**:
  ```java
  List<String> items() { synchronized (lock) { return List.copyOf(items); } }   // add() takes the same lock
  ```
* **Detect** (without the agent):
  ```java
  var detector = AsyncTestContext.unmodifiableViewBackingMutationDetector();
  detector.recordBackingWrite(items);        // before items.add(...)
  detector.recordViewRead(view, items);      // before a read of the view
  ```

### 173. Thread Context ClassLoader Leak
* **Severity**: `HIGH`
* **Trust tier**: **fact**: the class loader is read from the thread before and after the task and compared by identity, so the evidence class is `OBSERVED`; whether every later task on that thread was meant to run with the new one, as on a pool that belongs to one plugin, is your call.
* **Description**: Detects a task that calls `Thread.setContextClassLoader` and does not put the old one back (#2326). The setting belongs to the thread. On a pool the next task runs with it: `ServiceLoader`, JDBC, JNDI, XML and logging look their implementations up in a class loader that task never asked for, and the thread keeps the loader and all its classes alive after the plugin or the web application is gone.
* **Not reported**: a task that restores it in a `finally`, whether it returned or threw; a task on a thread of its own; a pool class of your own that restores it in `afterExecute`; a class loader set on a thread before it starts, as a `ThreadFactory` does.
* **Without the agent**: the test body counts as a task, on each worker in each round, so a body that leaves its class loader changed is reported with nothing recorded.
* **With the agent**: each task handed to an executor is watched as well, and the finding names the `setContextClassLoader` call. On a `ThreadPoolExecutor`, a `ScheduledThreadPoolExecutor` or a `ForkJoinPool` of its own the task is reported as it ends. On any other executor, and on the common pool, which clears the setting between most tasks from JDK 25 on, it is reported once a later task began with it.
* **Set from outside**: a woven `other.setContextClassLoader(loader)` on a thread that is already running (#2346) is reported once a task begins on that thread with the loader still there, with the thread and the line that set it (`setBy`). The task it falls into is not named for it, and putting the old one back before the next task begins is silent.
* **Buggy Code**:
  ```java
  pool.submit(() -> {
      Thread.currentThread().setContextClassLoader(plugin.classLoader());
      return plugin.render(report);
  });
  ```
* **Fixed Code**:
  ```java
  pool.submit(() -> {
      Thread thread = Thread.currentThread();
      ClassLoader before = thread.getContextClassLoader();
      thread.setContextClassLoader(plugin.classLoader());
      try {
          return plugin.render(report);
      } finally {
          thread.setContextClassLoader(before);
      }
  });
  ```
* **Detect** (a task of your own, without the agent):
  ```java
  var detector = AsyncTestContext.threadContextClassLoaderLeakDetector();
  detector.recordTaskStart();
  try { plugin.render(report); } finally { detector.recordTaskEnd(); }
  ```

### 174. Cleaner Self Reference Leak
* **Severity**: `HIGH`
* **Trust tier**: **verdict**: the fields of the action are followed to the registered object and compared by identity, so the evidence class is `OBSERVED`. A program that only ever frees through `clean()` works; its safety net does not.
* **Description**: Detects an action given to `Cleaner.register(object, action)` that holds `object` (#2324). The `Cleaner` keeps the action until the object can no longer be reached, and the action keeps the object reachable. So the object is never collected, the action never runs, and the memory, file or handle it was to free stays taken. A lambda that reads a field of `this`, `this::free` and an inner class all hold `this`.
* **Followed**: `final` fields, up to four deep, which is what a lambda captures and what an inner class keeps. A field of the action itself that is not `final` is followed as well, and looked at again at the end of the run, since the program may clear it.
* **Not reported**: an action that holds only the handle, or a `WeakReference` to the object; a path through any other field that can change, through an array, or through a collection or another class of the JDK. The program may cut such a path later, so those are missed rather than guessed at.
* **Beside it**: [Blocking Cleaner Action](#168-blocking-cleaner-action) is about an action that runs and waits. One reported here never runs, so nothing else can be said about it.
* **With the agent**: every woven `Cleaner.register` is looked at with nothing recorded.
* **Buggy Code**:
  ```java
  Window() {
      this.handle = open();
      CLEANER.register(this, () -> free(handle));   // handle is this.handle
  }
  ```
* **Fixed Code**:
  ```java
  private record Freeing(long handle) implements Runnable {
      public void run() { free(handle); }
  }

  Window() {
      this.handle = open();
      CLEANER.register(this, new Freeing(handle));
  }
  ```
* **Detect** (without the agent):
  ```java
  var detector = AsyncTestContext.cleanerSelfReferenceLeakDetector();
  detector.recordRegistration(window, action);
  CLEANER.register(window, action);
  ```

### 175. Shared SSLEngine
* **Severity**: `HIGH`
* **Trust tier**: **verdict**: two threads made the same call on one engine in one round, with no lock in common and in no happens-before order, so the evidence class is `CONTEXTUAL`. A lock the agent cannot see is the way it can be wrong.
* **Description**: Detects an `SSLEngine` that two threads call `wrap` on, or `unwrap`, at the same time (#2328). TLS numbers its records and the peer decrypts each with the number it expects. Two threads that wrap and then send may send in the other order, and the peer ends the connection with `bad_record_mac`. The JDK's engine takes a lock inside each call. That keeps its state whole and does not help here, since the order is lost between the call and the send.
* **Measured**: two threads that wrapped 20,000 messages each into one queue broke the connection in 6 of 6 runs, after 127 to 11,775 records (JDK 21 and 27). With one lock around `wrap` and the `put`, all 40,000 arrived in every run.
* **Not reported**: one thread that wraps beside one that unwraps, which the documentation of `SSLEngine` allows; calls under one lock per direction, or under the engine's own monitor; an event loop that hands the connection to another in order; `beginHandshake`, `closeInbound` and `closeOutbound` beside any other call.
* **A limit**: the lock has to be held until the record is sent, and the detector sees only that it was held during the call.
* **With the agent**: every woven `wrap` and `unwrap` is recorded, on any subclass of `SSLEngine`.
* **Buggy Code**:
  ```java
  void send(ByteBuffer message) throws SSLException {
      ByteBuffer record = ByteBuffer.allocate(size);
      engine.wrap(message, record);
      outbound.add(record.flip());
  }
  ```
* **Fixed Code**:
  ```java
  void send(ByteBuffer message) throws SSLException {
      ByteBuffer record = ByteBuffer.allocate(size);
      synchronized (outbound) {
          engine.wrap(message, record);
          outbound.add(record.flip());
      }
  }
  ```
* **Detect** (without the agent):
  ```java
  AsyncTestContext.sharedSslEngineDetector().recordWrap(engine, "to the peer", Thread.currentThread());
  engine.wrap(message, record);
  ```

### 176. LockSupport Misuse
* **Severity**: `MEDIUM` for a park with a lock held, `HIGH` for one that has not returned when the run ends, and `HIGH` for a loop that spins on an interrupt
* **Trust tier**: **fact**: the lock itself is asked whether the thread holds it and the thread whether it is interrupted, so the evidence class is `OBSERVED`; whether the thread that unparks this one needs that lock is your call. A lock written by hand and taken inside another one parks under it by design.
* **Description**: Detects the two ways `LockSupport.park` differs from the waits it is mistaken for (#2331).
  * `Object.wait` and `Condition.await` release their lock. `park` releases nothing: everybody else stays out of the lock, and if the thread that should call `unpark` needs it first, both wait for good.
  * `Thread.sleep` and `Object.wait` throw on an interrupt and clear it. `park` returns at once and leaves it set, so the next call returns at once too, and the loop around it spins at full speed.
* **Not reported**: a park with no lock held; a loop that calls `Thread.interrupted()`, or stops when it is interrupted; fewer than three calls in a row at one place that returned because of an interrupt; a lock the agent cannot see taken.
* **Beside it**: [Sleep-in-Lock Detector](04-hygiene-and-resources.md#50-sleep-in-lock-detector) is the same mistake with `Thread.sleep`.
* **With the agent**: `park`, `parkNanos` and `parkUntil`, with and without a blocker, are watched under every lock the agent saw taken. The finding names the lock, the call, how often it happened and the longest wait.
* **Buggy Code**:
  ```java
  synchronized void awaitOpen() {
      waiter = Thread.currentThread();
      while (!open) {
          LockSupport.park(this);   // open() is synchronized too, and never gets in
      }
  }
  ```
* **Fixed Code**:
  ```java
  void awaitOpen() {
      synchronized (this) { waiter = Thread.currentThread(); }
      boolean interrupted = false;
      while (!open) {               // volatile
          LockSupport.park(this);
          interrupted |= Thread.interrupted();
      }
      if (interrupted) { Thread.currentThread().interrupt(); }
  }
  ```
* **Detect** (without the agent):
  ```java
  var detector = AsyncTestContext.lockSupportMisuseDetector();
  detector.recordPark(lock);
  LockSupport.park();
  detector.recordParkReturned();
  ```

### 177. AtomicReference Compare-and-Set by Value
* **Severity**: `HIGH`
* **Trust tier**: **verdict**: the swap was made and refused, the object there equals the one expected, and that one was never in a reference, so it was not read from one. The evidence class is `OBSERVED`.
* **Description**: Detects a `compareAndSet` that expects a value and not the object that is there (#2332). `AtomicReference` compares with `==`. Two boxes of 1000, or a text from a file and the literal it equals, are two objects, so the swap fails: a single one is lost, and a loop that boxes its expectation again on each round never ends. It passes its tests, because `Integer.valueOf` hands out one object for each number from -128 to 127 and equal literals are one object.
* **Not reported**: a swap that expects an object that was in a reference before, whether the program read it there or stored it itself: a correct loop fails that way when another thread stores an equal value in between. So a constant that was in the reference earlier, such as the literal `"NEW"`, is not reported when an equal text took its place. Neither is a swap that worked because the number is a small one, nor one whose stamp or mark did not match either.
* **What is looked at**: the boxes, `String`, `BigInteger`, `BigDecimal`, `UUID`, the `java.time` values, and an `Optional` of one of these. The `equals` of the program's own classes is never called. The report names the type and never the value.
* **With the agent** (`fields=true`, which weaves the atomics): every compare-and-set and exchange of an `AtomicReference`, `AtomicReferenceArray`, `AtomicStampedReference` or `AtomicMarkableReference` is watched, except the forms with plain memory semantics. A field reached through an `AtomicReferenceFieldUpdater` or a `VarHandle` is not: it can also be written with no call to see.
* **Buggy Code**:
  ```java
  AtomicReference<Integer> count = new AtomicReference<>(0);

  void increment() {
      int seen;
      do {
          seen = count.get();                        // unboxed
      } while (!count.compareAndSet(seen, seen + 1)); // boxed again: another object from 128 on
  }
  ```
* **Fixed Code**:
  ```java
  AtomicInteger count = new AtomicInteger();
  void increment() { count.incrementAndGet(); }

  // or keep the object:
  Integer seen = ref.get();
  ref.compareAndSet(seen, seen + 1);
  ```
* **Detect** (without the agent):
  ```java
  var detector = AsyncTestContext.atomicReferenceValueIdentityCasDetector();
  detector.recordInReference(count.get());
  if (!count.compareAndSet(expected, next)) {
      detector.recordRefused("AtomicReference", expected, count.get());
  }
  ```

### 178. Non-Parallel-Capable ClassLoader
* **Severity**: `MEDIUM` for a loader two or more threads load with, `HIGH` for two that call into each other with their locks held
* **Trust tier**: **fact**: the loader is asked with `isRegisteredAsParallelCapable()` and the thread whether it holds the loader's monitor, so the evidence class is `OBSERVED`; whether the program loads enough classes at once for it to matter is your call.
* **Description**: Detects a class loader of the program that threads share and that never called `ClassLoader.registerAsParallelCapable()` (#2329). Loading a class takes one lock for each class name in a registered loader, and the loader itself in any other. So its loads wait for each other, and two such loaders that ask each other for classes deadlock once a thread comes from each side. That is why the JDK added the registration.
* **The trap**: a loader that does call it is still not registered when one of your own superclasses of it did not. The call returns `false`, and nothing else says so. `URLClassLoader` is registered; a subclass of it is not until it registers itself.
* **Not reported**: a registered loader; the JDK's own loaders; one that a single thread loads with; two loaders that call into each other only while the thread holds one common lock. A class the JVM loads by itself, to link another one, is not a call the agent sees.
* **With the agent**: `ClassLoader.loadClass(String)` and `Class.forName(String, boolean, ClassLoader)` are watched.
* **Buggy Code**:
  ```java
  class PluginLoader extends URLClassLoader {
      PluginLoader(URL[] jars) { super(jars); }

      @Override
      protected Class<?> findClass(String name) throws ClassNotFoundException {
          // asks the plugin it depends on, which asks back, each holding its own lock
          return ownsIt(name) ? super.findClass(name) : dependency.loadClass(name);
      }
  }
  ```
* **Fixed Code**:
  ```java
  class PluginLoader extends URLClassLoader {
      static { ClassLoader.registerAsParallelCapable(); }   // in each class down from the JDK's
      // ...
  }
  ```
* **Detect** (without the agent):
  ```java
  var detector = AsyncTestContext.nonParallelCapableClassLoaderDetector();
  detector.enterLoad(loader);
  try {
      loader.loadClass(name);
  } finally {
      detector.exitLoad();
  }
  ```

### 179. Shutdown Hook Misuse
* **Severity**: `MEDIUM`
* **Trust tier**: **fact**: the hooks were registered and never removed, so the evidence class is `OBSERVED`; whether the program makes enough of the objects behind them to matter is your call.
* **Description**: Detects shutdown hooks that one place in the program keeps registering and nobody removes (#2330). The JVM holds each thread given to `Runtime.addShutdownHook`, and everything it refers to, until it ends or `removeShutdownHook` is called. A client or a pool that registers a hook when it opens and forgets it when it closes is never collected, and when the JVM ends, the hooks of all of them start at once.
* **When a place is reported**: the hooks it left behind come from more than one round, or from more than one thread. The second is also what two threads do that both found a component not started yet, so its hook is there twice.
* **Not reported**: the one hook of a component that lives as long as the program; several that one thread registers in one round, as a helper does for several such components; a hook that `close()` removes.
* **Not seen**: `System.exit` inside a hook, which waits for the shutdown it is part of and hangs the JVM, and `addShutdownHook` or `removeShutdownHook` there, which throw `IllegalStateException`. Hooks run when the JVM ends, after the run has reported.
* **With the agent**: `Runtime.addShutdownHook` and `removeShutdownHook` are watched. The finding names the place, how many hooks it left, and from how many rounds and threads.
* **Buggy Code**:
  ```java
  class Client implements AutoCloseable {
      Client() {
          Runtime.getRuntime().addShutdownHook(new Thread(this::close));
      }

      @Override public void close() { connection.close(); }   // the hook, and this, stay
  }
  ```
* **Fixed Code**:
  ```java
  class Client implements AutoCloseable {
      private final Thread hook = new Thread(connection::close);

      Client() { Runtime.getRuntime().addShutdownHook(hook); }

      @Override public void close() {
          connection.close();
          Runtime.getRuntime().removeShutdownHook(hook);   // not from the hook itself: it throws there
      }
  }
  ```
* **Detect** (without the agent):
  ```java
  var detector = AsyncTestContext.shutdownHookMisuseDetector();
  detector.recordRegistered(hook);
  Runtime.getRuntime().addShutdownHook(hook);
  // and in close()
  if (Runtime.getRuntime().removeShutdownHook(hook)) {
      detector.recordRemoved(hook);
  }
  ```
