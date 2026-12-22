# Phase 27: resource lifecycle, I/O and context hand-off

Part of the [Detector Catalog](../DETECTOR_CATALOG.md).

Detectors for the edges of a resource's life and for the work that crosses threads with it: a
close racing the operations it ends, and the hand-offs that lose what travelled with the task.
Each is backed by a pair in `DetectorAccuracyEvalTest` and the corpus recording lane: the buggy
shape fires, the correctly guarded twin stays silent.

## Phase 27: Resource Lifecycle (1.16.0+)

### 150. Concurrent Close Race
* **Severity**: `HIGH`
* **Trust tier**: **fact**: every finding is graded FACT. A finding on a `ZipFile`, `Deflater`, `Inflater`, `RandomAccessFile`, `Scanner` or `Formatter` the agent bracketed is graded on `OBSERVED` evidence, since the spans are the JDK calls themselves; one on a resource the test recorded is graded on `ASSERTED` evidence, since the spans are where the test put them, and says the recorded spans overlapped across threads; whether the resource tolerates that is the reader's call. The row's evidence class is `OBSERVED`, the class of its strongest grade.
* **Description**: Detects a resource whose `close()` races its own operations or a second `close()` on another thread (#2162). A shared `AutoCloseable` that frees a native handle, a buffer or a connection usually guards its teardown with a plain `boolean closed`, which two threads both read as `false`: both free the handle (LmdbJava's `Env.close()`, async-findings #1991), an operation still in flight reads what the close is freeing (Apache CXF's `contentLength()` racing `close()`, #1995), or an operation starts after another thread's close returned (Axon delivering to a closed stream, #1893). The test, or the resource, records where each operation and the teardown begin and end: `recordOperationStart(resource, name)` once the operation has passed the resource's open check, `recordOperationEnd(resource)`, and `recordCloseStart(resource)` / `recordCloseEnd(resource)` around the part of `close()` that actually tears down, after the caller has won whatever gate makes close idempotent. Each record takes a number from one sequence, and a round's records are replayed in that order when the round ends, so no clock decides anything. Four findings: `concurrentClose` (a teardown started while another thread's was running), `doubleClose` (a teardown ran after another thread's had finished), `useDuringClose` (an operation and a teardown overlapped on two threads, whichever started first) and `useAfterClose` (an operation started after another thread's teardown finished). It errs toward silence: records on one thread never pair with each other, so a `close()` that flushes through the resource's own operations, or a thread closing twice, is not reported; records from two rounds never pair, since the runner orders rounds; the loser of an `AtomicBoolean` gate records nothing; and past 4,096 records per resource in a round the rest are dropped, counted in `droppedEvents()`, unless a close was recorded in that round: then records are kept up to 8,192, so a long operation loop cannot drop the close and a use after it (#2200), and a thread whose operation end was dropped counts as inside no operation when the round's first close starts (#2206). A resource closed on purpose to unblock a reader, such as a `Socket` closed under a blocked `read()`, overlaps by design: leave that operation unrecorded. With the agent attached and `collections=true`, a `ZipFile` or `JarFile` needs no recording (#2180): every woven call to `getEntry`, `getInputStream`, `entries`, `stream`, `size`, `getComment`, `getJarEntry`, `getManifest` and `close()` in `includes=` is bracketed by the library. A zip's close, unless a subclass overrides it, is the JDK's, idempotent by the `Closeable` contract, so its closes are never paired with each other (`recordIdempotentCloseStart`), only with the operations: a read that starts after, or runs during, another thread's close is reported. A `Deflater` or `Inflater` is followed the same way (#2200): its woven `setInput`, `deflate`, `inflate`, `finish` and `reset` are operations and `end()`, or on JDK 25 and later `close()`, its idempotent close, through the hooks the agent already weaves for `SHARED_DEFLATER`, so an inflater used after, or while, another thread ends it is reported (`InflaterEndRaceWeavingTest` and its twin, `AgentZlibCloseRaceHooksTest`). Only the JDK classes themselves are followed: a subclass may override `end()` to do something else, such as hand the object back to a pool. A `RandomAccessFile`, again that class alone, is followed through `read`, `readFully`, `readLine`, `skipBytes`, `write`, `writeBytes`, `writeChars`, the `UTF` and every primitive's reads and writes, `seek`, `getFilePointer`, `length`, `setLength` and `close()`, and not through `getChannel()` (#2206): a write after another thread's close throws an `IOException` that a store often logs and drops, which is how QuickFIX/J's `FileStore.reset` loses a message while another thread sends (async-findings 90; `FileCloseRaceWeavingTest` and its twin, `AgentCloseHooksTest`). A `Scanner` (a final class) is followed through `hasNext`, `next`, `hasNextLine`, `nextLine`, `hasNextInt`, `nextInt`, `hasNextLong`, `nextLong` and `close()`, which has no effect once closed: a read after another thread's close throws `IllegalStateException` (`ScannerCloseRaceWeavingTest` and its twin). Its pattern and radix overloads, `findInLine`, `skip` and the other typed reads are not followed. A `Formatter` (final too) is followed through both `format` overloads, `flush`, `out`, `locale`, `toString` and `close()`, each on a call typed `Formatter` (`String.valueOf`, string concatenation and a `Flushable`-typed `flush` are not followed): a write after another thread's close throws `FormatterClosedException`, which a caller that drops it turns into a lost line (`FormatterCloseRaceWeavingTest` and its twin). Streams, readers, writers and channels, and what goes through `RandomAccessFile.getChannel()`, stay recording-only (#2206, accepted): closing one to unblock a reader blocked in it is the designed way to stop that reader (an `AsynchronousCloseException` on a channel, a `SocketException` on a socket's stream), the async-findings probes met no other close race on them, and their `read` and `write` are the hottest calls the agent weaves, so a bracket there would cost every file read for no finding. A resource of your own keeps its record calls: a woven `close()` call site cannot tell a close that won its gate from one that returned at it, so it would fire on the safe twin.
* **Buggy Code**:
  ```java
  private boolean closed;

  public void close() {
      if (closed) return;          // both closers read false
      Native.free(handle);         // and both free the handle
      closed = true;
  }
  ```
* **Fixed Code**:
  ```java
  private final AtomicBoolean closed = new AtomicBoolean();

  public void close() {
      if (!closed.compareAndSet(false, true)) return;   // exactly one caller tears down
      Native.free(handle);
  }
  ```
* **Detect**:
  ```java
  var d = AsyncTestContext.concurrentCloseRaceDetector();
  d.recordOperationStart(channel, "read");   // inside read(), after the open check
  d.recordOperationEnd(channel);
  d.recordCloseStart(channel);               // inside close(), after winning the closed flag
  d.recordCloseEnd(channel);
  ```

### 151. Pooled Object Use After Return
* **Severity**: `CRITICAL` for a dual lease or a double return, `HIGH` for a use after return
* **Trust tier**: **fact**: every finding is graded FACT. A use after return a woven field access, or without `fields=true` a woven call of one of the object's methods (#2201, #2207), drew is graded on `OBSERVED` evidence; a finding drawn from the test's own records on `ASSERTED` evidence. The row's evidence class is `OBSERVED`, the class of its strongest grade.
* **Description**: Detects a pooled object used after it went back to its pool, returned twice, or lent to two borrowers at once (#2163). A pool lends each object to one borrower at a time, which is the only thing that makes the object safe to use without a lock. A caller that keeps using a connection after returning it interleaves with the next borrower; a caller that returns an object twice (once in a `finally`, once on an error path) leaves it in a queue-backed pool's idle queue twice, so the next two borrowers both get it. commons-pool2's `GenericObjectPool` refuses the second return itself; hand-rolled pools and the callers of any pool do not, and Agroal's session borrowing across rounds (async-findings #1896) was caught only by a hand-written invariant. Record `recordBorrowed(pool, x)` when a borrower takes the object, `recordReturned(pool, x)` once the pool has accepted it back (a pool that ignores a second return records nothing, which keeps it silent), and `recordUse(x, name)` where a thread operates on it. Each object's lease is advanced under the object's own lock as each record arrives and outlives a round, as the pool does, so record a return before the object goes back where the next borrower can take it: recorded after, a correct pool's next borrow can arrive first and read as a dual lease. `dualActiveLease` is a borrow while the object is still lent, `doubleReturn` a return while it is already back after a lease, `useAfterReturn` a use while it is back in the pool, or by the thread that returned it while a later borrower holds it. It errs toward silence: a use by a helper the holder handed the object to inside its lease is not reported, a first return with no borrow is a pool filling itself, and an object whose first record is a use is not tracked. With the agent attached and `fields=true`, a commons-pool2 `GenericObjectPool`, `GenericKeyedObjectPool` or `SoftReferenceObjectPool` needs no recording (#2183): a woven `borrowObject` records the borrow, a woven `returnObject` the return while the object is lent (the pool refuses a second one, so it changes nothing), and every woven access to a field of the object is a use, so a caller reading a connection after returning it is reported. The agent's default mode, with no option set, does the same through what it weaves there (#2201): `PoolHandOffWeaver` weaves the same pools' `borrowObject` and `returnObject`, and every call of a getter, a setter (#2201) or another non-private method (#2207) of the lent object is a use when the object's class is in `includes=`, so a connection read through its getter, or a session asked to `query()`, after it went back is reported (`DefaultModeUseAfterReturnTest`, which runs the fix in the same JVM and requires it silent). `toString`, `equals`, `hashCode`, `compareTo`, `finalize()` and `close()` are no use, nor is what they or another method of the object call on it. A field read directly, not through an accessor, needs `fields=true`, and a Jedis or JDBC connection outside `includes=` reports nothing there. The agent does not see every borrow and return (one made through `pool::borrowObject`, outside `includes=` or on a thread of no run), so before it reports a use of an object that looks returned it asks the pool itself, and reports only if the pool has it back (an object it destroyed instead, past `maxIdle` for example, draws nothing); a pool it cannot read reports nothing, and the run names it once in `runner.telemetry.pool-unreadable` at INFO. On a module path the agent opens commons-pool2's `impl` package to the library for that (#2211). A use the agent sees while another thread holds the next lease is not reported, since that thread may have handed the object on; only a recorded use by the last returner is. Asking whether the use is ordered after the new borrow cannot separate the two: a hand-off through a lock or a `synchronized` field, the usual one, is deliberately no happens-before edge, so a correct hand-off would read as stale (#2213, accepted). The same stale use is reported whenever the object is idle when it happens. An access made inside the pool's own call, a factory's `passivateObject` or `activateObject` on the returning or borrowing thread (#2141), is the pool's: only for an access that would otherwise be reported is the stack asked whether a pool frame is on it. Those pools refuse a second return and never lend one object twice, so through them only `useAfterReturn` can occur; a hand-rolled pool keeps its record calls.
* **Buggy Code**:
  ```java
  Connection c = pool.borrow();
  try {
      c.send(request);
  } catch (IOException e) {
      pool.release(c);       // released on the error path...
      throw e;
  } finally {
      pool.release(c);       // ...and again here: the idle queue now holds c twice
  }
  ```
* **Fixed Code**:
  ```java
  Connection c = pool.borrow();
  try {
      c.send(request);
  } finally {
      pool.release(c);       // exactly once; and release() ignores an object it has not lent
  }
  ```
* **Detect**:
  ```java
  var d = AsyncTestContext.pooledObjectUseAfterReturnDetector();
  d.recordBorrowed(pool, c);       // after borrow() returned it
  d.recordUse(c, "send");
  d.recordReturned(pool, c);       // once the pool accepted it
  ```

### 152. Alien Call Under Lock
* **Severity**: `HIGH`
* **Trust tier**: **fact**: the detector asks the lock itself whether it is held, so the evidence class is `CONTEXTUAL`; it stays at FACT because what the callback did inside the bracket is recorded, not observed.
* **Description**: Detects an alien callback (a listener, `Supplier`, `Function`) invoked while the caller holds its own lock, where the callback takes another lock, blocks, or calls back into the lock's owner (#2165). This is the "open call" rule of *Java Concurrency in Practice* 10.1.4 and *Effective Java* Item 79. A listener that takes its own lock under the notifier's lock is a lock-order deadlock waiting for one call in the other direction, which `LOCK_ORDER` sees only when both orders run in one test; a callback that blocks holds every peer of the component; one that calls back in finds the invariants half-updated or, on a non-reentrant lock, hangs, as Helidon's context `Supplier` did (async-findings #2003). The component brackets each callback with `enterCallback(lock, name)` and `exitCallback()`; inside, `recordLockAcquired(lock)`, `recordBlocking(op)` and `recordReentry(lock)` mark what the callback did. The detector asks the lock whether this thread holds it (`Thread.holdsLock` for a monitor, `isHeldByCurrentThread` for a `ReentrantLock`, the hold counts for a `ReentrantReadWriteLock`), so the open-call fix keeps every probe and stays silent. Findings: `externalLock`, `blockingCall`, `reentry`. A pure callback under the lock records nothing and is silent; a `StampedLock` or a `ReadLock` view cannot be asked and counts as not held; a bracket a body left open is dropped at the next round start. With the agent (`collections=true`) nothing needs recording for the common shape (#2184): a call of `Runnable.run` (also one typed to a `FutureTask` subclass, #2206 review; a JDK `FutureTask` hides whose task it runs and is left out, however the call is typed), `Callable.call`, `Supplier.get`, `Consumer`/`BiConsumer.accept`, `Function`/`BiFunction.apply` or `Predicate`/`BiPredicate.test` made while a lock is held opens a frame under the innermost held lock when the target's class lies in another package than the dispatching class (a lambda, nested class or task class of the dispatcher's own package is the component's own code: Caffeine runs its maintenance tasks under its eviction lock this way, and they re-take it by design; the dispatcher is the first frame outside the library's own hooks), and the woven monitor and `Lock` acquisitions and the woven blocking waits (sleep, `Object.wait`, `Condition.await`, `Thread.join`, latch, barrier, queue take, `Future.get`, `CompletableFuture.join`, blocking file and socket I/O) inside it are charged to it. A callback dispatched through an interface of the code's own (a `Listener.onEvent`) is not woven and still needs the bracket; woven events are charged only to frames the agent opened, so a hand-placed bracket does not count them twice.
* **Buggy Code**:
  ```java
  synchronized void publish(Event e) {
      for (Listener l : listeners) {
          l.onEvent(e);          // the listener takes the audit log's lock under ours
      }
  }
  ```
* **Fixed Code**:
  ```java
  void publish(Event e) {
      List<Listener> snapshot;
      synchronized (this) {
          snapshot = List.copyOf(listeners);
      }
      for (Listener l : snapshot) {
          l.onEvent(e);          // an open call: no lock of ours is held
      }
  }
  ```
* **Detect**:
  ```java
  var d = AsyncTestContext.alienCallUnderLockDetector();
  d.enterCallback(this, "listener");     // around each callback, in both versions
  l.onEvent(e);                          // inside: d.recordLockAcquired(auditLock)
  d.exitCallback();
  ```

### 153. Blocking I/O Under Lock
* **Severity**: `HIGH` when two or more threads made the I/O under one lock, or a thread was queued on the lock during it; `MEDIUM` for one thread
* **Trust tier**: **fact**: the detector confirms every lock against the lock itself, so the evidence class is `CONTEXTUAL`; it stays at FACT because `recordBlockingIo` still takes the caller's word that a call blocked, and the report does not grade the woven calls apart.
* **Description**: Detects blocking network, database, DNS or disk I/O made while the calling thread holds a lock (#2170). `synchronized (cache) { return httpClient.send(...); }` makes every cache hit wait behind a remote call, up to its socket timeout, and nothing fails: the service runs at the speed of its slowest call, one caller at a time. `SLEEP_IN_LOCK` sees only `Thread.sleep`, the pool-blocking detectors ask which pool a call runs on, and since JEP 491 a virtual thread no longer pins in `synchronized`, so the pinning detectors go quiet while the convoy stays. With the agent attached (`collections=true`) the file, socket, HTTP, DNS and JDBC calls are woven and reach it with nothing recorded (#2185; the list is in the [catalog's feed section](../DETECTOR_CATALOG.md#what-feeds-each-detector)); without it, record each blocking call with `recordBlockingIo(target, operation)`. The detector walks the thread's `HeldLocks` set (locks declared with `AsyncTestContext.holdingLock`, and with the agent every woven `synchronized` block and `Lock` call) from the innermost outwards and charges the call to the first lock it confirms (`Thread.holdsLock`, `isHeldByCurrentThread`, the read-write hold counts); `recordBlockingIo(lock, target, operation)` names the lock instead. A lock the thread does not hold is never believed, so moving the call out of the lock silences it with the probe in place. `ioUnderSharedLock` (HIGH) needs two threads or a queued waiter; `ioUnderLock` (MEDIUM) is one thread. In-memory targets (`ByteArrayInputStream`/`OutputStream`, `StringReader`/`Writer`, the char-array pair) and a stream's lock on itself are silent.
* **Buggy Code**:
  ```java
  synchronized String get(String key) {
      return entries.computeIfAbsent(key, k -> Files.readString(file));   // every lookup waits on the disk
  }
  ```
* **Fixed Code**:
  ```java
  String get(String key) {
      synchronized (this) {
          String hit = entries.get(key);
          if (hit != null) return hit;
      }
      String loaded = Files.readString(file);                            // no lock held
      synchronized (this) {
          String raced = entries.putIfAbsent(key, loaded);
          return raced == null ? loaded : raced;
      }
  }
  ```
* **Detect**:
  ```java
  AsyncTestContext.blockingIoUnderLockDetector().recordBlockingIo(file, "Files.readString");
  ```

### 154. Deadline Outlived Mutation
* **Severity**: `HIGH`
* **Trust tier**: **fact**: the agent feeds it, and at each write the detector asks the attempt's bounded future itself whether it completed with a `TimeoutException`, so the evidence class is `OBSERVED`; it stays at FACT because which writes count as the attempt's shared state is decided by what the attempt was handed, not by observing another thread read it.
* **Description**: Detects a task that writes shared state after the deadline its caller waited on has passed (#2169). `orTimeout`, `completeOnTimeout` and a timed `Future.get` bound the caller's wait and nothing else: the attempt keeps running, so when the caller retries or falls back, the timed-out attempt finishes in the background and writes the ledger or the row anyway, and the charge lands twice. Ignite 3's commit after a timeout (async-findings #1917) and OpenFeign's retry racing its cancel (#2025) are this shape; the cancellation-propagation detector sees only `cancel()`, which none of these calls make. Name each attempt by an object, pass its bounded future to `watch(future, attempt)` (or call `recordDeadlineExpired(attempt)` after a timed `get` threw), and call `recordMutation(attempt, target)` where it writes. A write is reported when, at that moment, the attempt's deadline has expired: recorded so, or its watched future completed with a `TimeoutException`. Findings are grouped per target (`mutationAfterDeadline`, with write and attempt counts). An attempt that finishes in time, or checks its future or a flag and stops before writing, is silent; a `completeOnTimeout` counts only when recorded, since its value cannot be told from an in-time one. With the agent (`collections=true`, and `fields=true` for field writes) the common shape needs no recording (#2186): a woven `orTimeout` or `completeOnTimeout` on a future a woven `supplyAsync` or `runAsync` returned, or a woven timed `get` of one that timed out, puts the deadline on that task, and the woven field writes and collection mutations it makes afterwards are judged. Only state the task was handed counts: a static field, an object its function captured or reaches from there within three references, or one a static field of the function's declaring class refers to, read once when the deadline is set. An object the task allocates is never among them, so its scratch writes are not judged; a `completeOnTimeout` counts as expired when the future is done while its task still runs.
* **Buggy Code**:
  ```java
  CompletableFuture<Receipt> first = supplyAsync(() -> {
      Receipt r = gateway.charge(order);
      ledger.add(r);                       // runs even after orTimeout gave up on it
      return r;
  }).orTimeout(2, SECONDS);
  // on TimeoutException: charge again
  ```
* **Fixed Code**:
  ```java
  CompletableFuture<Receipt> first = supplyAsync(() -> {
      Receipt r = gateway.charge(order);
      if (bounded.isDone()) return r;      // the caller stopped waiting: do not apply it
      ledger.add(r);
      return r;
  });
  bounded = first.orTimeout(2, SECONDS);   // and key the ledger by order id
  ```
* **Detect**:
  ```java
  var d = AsyncTestContext.deadlineOutlivedMutationDetector();
  d.watch(bounded, attempt);
  d.recordMutation(attempt, "ledger");    // inside the attempt, where it writes
  ```

### 155. Async Context Propagation Loss
* **Severity**: `HIGH`
* **Trust tier**: **fact**: the agent feeds it, and the detector compares the submitter's MDC and inheritable thread-locals, read when the task was handed over, with what the task's own woven read returns on its worker, so the evidence class is `OBSERVED`; it stays at FACT because a different value is judged a loss whether or not the task meant to work for another tenant.
* **Description**: Detects request, tenant or trace context that a task reads on its worker thread and finds missing, or holding another request's value, after an unstructured hand-off (#2175). A thread with a tenant in a `ThreadLocal`, a trace id in SLF4J's `MDC` or a user in a `ScopedValue` that hands work to `Executor.execute`, `submit` or a `CompletableFuture.*Async` does not hand the context with it: on the worker the `ThreadLocal` is empty, `MDC.get` returns `null`, a `ScopedValue.orElse` picks the default tenant, and an `InheritableThreadLocal` on a pre-started pool holds the value of whichever thread created the worker. `MDC_CONTEXT_LEAK` and the `ThreadLocal` detectors look at what a task leaves behind, not at what it was missing. On the submitter call `recordHandOff(handOff, key, value)` (or `recordThreadLocalHandOff`), inside the task `recordRead(handOff, key, observed)` (or `recordThreadLocalRead`). `contextLost` is a value the submitter had and the task does not see; `contextStale` is a different one. A propagating wrapper or `StructuredTaskScope` restores the value before the read, so the same probes stay silent. A key the submitter did not have, and a task that never reads it, are not reported. The report names keys and threads, never values, since tenant and user ids are what it would print. With the agent attached (`collections=true`) the MDC, `InheritableThreadLocal` and `ScopedValue` shapes need no recording (#2187): a woven `execute`, `submit`, `supplyAsync` or `runAsync` carries the submitter's MDC, the inheritable thread-locals it set and the scoped values a woven `where` bound that it has bound, and a woven `MDC.get`, `InheritableThreadLocal.get`, or `ScopedValue` `get`, `isBound`, `orElse` or `orElseThrow` inside the task is the read (the `ScopedValue` part on JDK 25 and later, where it is final API). A key the task writes itself first (`MDC.put`, `remove`, `setContextMap`, `clear`, a `set` of the thread-local, or a `where` of the scoped value) is no longer judged, and a plain `ThreadLocal` is never judged by the agent, since a per-thread cache differs per thread by design.
* **Buggy Code**:
  ```java
  MDC.put("tenantId", tenant);
  executor.execute(() -> audit.write(MDC.get("tenantId")));   // null on the pool thread
  ```
* **Fixed Code**:
  ```java
  Map<String, String> context = MDC.getCopyOfContextMap();
  executor.execute(() -> {
      MDC.setContextMap(context);
      try {
          audit.write(MDC.get("tenantId"));
      } finally {
          MDC.clear();
      }
  });
  ```
* **Detect**:
  ```java
  var d = AsyncTestContext.asyncContextPropagationLossDetector();
  d.recordHandOff(handOff, "tenantId", MDC.get("tenantId"));      // on the submitter
  d.recordRead(handOff, "tenantId", MDC.get("tenantId"));         // inside the task
  ```

### 156. NIO File Lock Concurrency
* **Severity**: `HIGH` for overlapping locks by two threads with no JVM lock in common; `MEDIUM` for a lock left valid at the end of a round
* **Trust tier**: **fact**: the detector confirms the JVM locks each attempt was made under and asks each `FileLock` whether it is still valid, so the evidence class is `CONTEXTUAL`; it stays at FACT because the report does not grade a woven attempt apart from a recorded one.
* **Description**: Detects `FileLock`s taken by two threads of one JVM on overlapping ranges of one file with nothing in the JVM serializing them, and file locks left valid at the end of a round (#2167). A `FileLock` is held on behalf of the whole JVM, not a thread or a channel: two threads locking overlapping ranges of one file, even through separately opened channels, do not wait for each other, and the second gets `OverlappingFileLockException` whenever the holds meet. In a test whose holds happen not to meet, the bug is latent. With the agent attached (`collections=true`) the `FileChannel` and `AsynchronousFileChannel` `lock` and `tryLock` calls are woven and need no probe (#2188); otherwise call `recordLockAttempt(path, position, size)` before `lock()`/`tryLock()` and `recordLockAcquired(path, lock)` with the result (alone it also counts as the attempt). At each attempt the detector notes the JVM locks the thread holds, walking its `HeldLocks` set and confirming each. Each round is judged when the next starts: `unserializedFileLock` is two threads with overlapping ranges on one file and no JVM lock in common, reported whether or not the holds met, which makes it deterministic; `leakedFileLock` is a recorded lock still valid at round end. Disjoint ranges, one thread locking twice, and spans serialized by a shared `synchronized` block or `ReentrantLock` are silent. Files are reported by name only.
* **Buggy Code**:
  ```java
  try (FileChannel ch = FileChannel.open(journal, WRITE, APPEND)) {
      FileLock lock = ch.lock();         // a second thread here: OverlappingFileLockException
      try { ch.write(entry); } finally { lock.release(); }
  }
  ```
* **Fixed Code**:
  ```java
  JOURNAL_LOCK.lock();                   // one ReentrantLock per file, inside the JVM
  try (FileChannel ch = FileChannel.open(journal, WRITE, APPEND)) {
      FileLock lock = ch.lock();         // only against other processes now
      try { ch.write(entry); } finally { lock.release(); }
  } finally {
      JOURNAL_LOCK.unlock();
  }
  ```
* **Detect**:
  ```java
  var d = AsyncTestContext.nioFileLockConcurrencyDetector();
  d.recordLockAttempt(journal, 0, Long.MAX_VALUE);
  FileLock lock = ch.lock();
  d.recordLockAcquired(journal, lock);
  ```

### 157. NIO Selector Concurrency
* **Severity**: `HIGH` for a key set used off the loop and for a registration off the loop with no wakeup; `MEDIUM` for a selector left open at the end of a round
* **Trust tier**: **fact**: the detector confirms the JVM locks each key-set use was made under and asks each selector whether it is still open, so the evidence class is `CONTEXTUAL`; it stays at FACT because the report does not grade a woven call apart from a recorded one.
* **Description**: Detects a `Selector`'s key set used off its event loop, channels registered off the loop with no wakeup, and selectors left open (#2166). A `Selector` is safe to share but its key sets are not: iterating `selectedKeys()` on one thread while another selects throws `ConcurrentModificationException` or corrupts the set (measured on JDK 21 and 27: 795 and 294 exceptions in 1.5 s). A `register()` or `interestOps` change from another thread does not block on JDK 11 and later, but a selection already in progress does not see it, so the loop sleeps until its timeout or an unrelated event (measured: 2.8 s of a 3 s timeout) unless `wakeup()` follows. With the agent attached (`collections=true`) the selector calls, `SelectableChannel.register` and the `SelectionKey` interest setters are woven and need no probe (#2189); otherwise call `recordSelect` before a select, `recordKeySetAccess` before using a key set, `recordRegister` or `recordInterestOpsChange` after one, `recordWakeup` at a wakeup and `recordOpened` after `Selector.open()`. Each round is judged when the next starts: `keySetRace` is a key-set use by one thread while another selected or used the key set, with no JVM lock in common (a selection counts as holding the selector and its selected-key set, which it synchronizes on); `registerWithoutWakeup` is a register or interest change by a thread that never selected, in a round where another thread selected, with no wakeup after it; `unclosedSelector` is a selector opened in the round and still open. A single-threaded loop, and the reactor pattern of a task queue plus `wakeup()`, are silent.
* **Buggy Code**:
  ```java
  // acceptor thread
  channel.register(selector, OP_READ);   // the loop, inside select(), does not see it
  // stats thread
  int ready = selector.selectedKeys().size();   // the loop is changing that set
  ```
* **Fixed Code**:
  ```java
  // acceptor thread: hand the work to the loop and wake it
  tasks.add(() -> channel.register(selector, OP_READ));
  selector.wakeup();
  // the loop thread runs tasks and is the only one touching the key sets
  ```
* **Detect**:
  ```java
  var d = AsyncTestContext.nioSelectorConcurrencyDetector();
  d.recordSelect(selector);
  selector.select();
  d.recordKeySetAccess(selector);
  ```

### 158. NIO Async Channel Concurrency
* **Severity**: `CRITICAL` for a buffer used while an asynchronous operation owns it; `HIGH` for a second read or write while one is pending on a socket channel; `MEDIUM` for a channel group left running at the end of a round
* **Trust tier**: **fact**: every finding is decided from the recorded submissions and completions (and `AsynchronousChannelGroup.isShutdown()`), and `unorderedSubmission` consults the happens-before model and the confirmed lockset, so the evidence class is `CONTEXTUAL` since #2190; it stays at FACT, and order is judged only on submissions the agent wove.
* **Description**: Detects overlapping reads or writes on an asynchronous socket channel, buffers used while an asynchronous operation owns them, and channel groups left running (#2173). An `AsynchronousSocketChannel` allows one pending read and one pending write: a second write while one is pending throws `WritePendingException`, which passes in tests whose writes never meet and is often caught and retried. Between `read(buf)` or `write(buf)` and its completion the proactor owns `buf`: clearing or refilling it in that window, even on the submitting thread, corrupts the bytes with no exception. Call `recordRead`/`recordWrite` before submitting, `recordCompleted` in the `CompletionHandler` or after `Future.get()`, `recordBufferAccess` before using a buffer and `recordGroupCreated` after creating a group. `pendingOverlap` is judged against what is pending at the second submission (not for `AsynchronousFileChannel`, which allows concurrent operations); `bufferInFlight` when a leased buffer is used or submitted again; `unshutdownGroup` at the end of a round. Completion-chained writes and buffer reuse after completion are silent. With the agent attached (`collections=true`) nothing needs recording (#2190): the `AsynchronousByteChannel`, `AsynchronousSocketChannel` and `AsynchronousFileChannel` reads and writes, the `AsynchronousChannelGroup` factories and the woven `ByteBuffer` calls feed it; a handler is wrapped inside the hook so its completion is recorded before the user's handler runs, and a returned `Future` is recorded as completed once it is done. Agent-fed submissions are also judged for order: `unorderedSubmission` (HIGH) is a read or write submitted by another thread than the previous one in the same direction on the channel, in the same round, with neither a happens-before edge nor a confirmed JVM lock in common, reported even when the two did not meet. A write chained from the completion handler is ordered, because the handler's thread receives the submitter's clock; hand-recorded submissions are not judged for order.
* **Buggy Code**:
  ```java
  channel.write(buf);                  // pending until the peer reads
  buf.clear();                         // the proactor is still sending from buf
  buf.put(nextMessage);
  ```
* **Fixed Code**:
  ```java
  channel.write(buf).get();            // or reuse it in the CompletionHandler
  buf.clear();
  buf.put(nextMessage);
  ```
* **Detect**:
  ```java
  var d = AsyncTestContext.nioAsyncChannelConcurrencyDetector();
  d.recordWrite(channel, buf);
  Future<Integer> f = channel.write(buf);
  f.get();
  d.recordCompleted(channel, buf);
  ```

### 159. Mapped Byte Buffer Lifecycle Race
* **Severity**: `CRITICAL` for a mapped buffer or a view of it used after its unmap, or past the size its file was truncated to; `HIGH` for a file truncated below a live mapping
* **Trust tier**: **fact**: every finding is decided from the map, view, use, unmap and truncate calls, recorded or woven. The evidence class is `CONTEXTUAL` since #2191, because `unorderedUnmap` reads the happens-before model and the lockset.
* **Description**: Detects a mapped buffer, or a slice or duplicate of one, used after its mapping was unmapped, and a file truncated below a mapping that is still live (#2174). A `MappedByteBuffer` has no `close()`, so storage engines unmap with `Unsafe.invokeCleaner`; a slice or duplicate shares the root's address and, used after the unmap, crashes the JVM with `SIGSEGV` or reads whatever was mapped there next. Truncating the file below a live mapping turns any later access past the new end into `SIGBUS` on Linux (Windows refuses the truncate). Neither is an exception a test can catch, so the detector judges the recorded sequence before the access runs. Call `recordMapped(path, buffer, position)` after `FileChannel.map`, `recordView(parent, view, offset)` for each slice or duplicate, `recordAccess` before using a buffer, `recordUnmap` before the cleaner runs and `recordTruncate(path, newSize)` before a truncate. `useAfterUnmap` and `accessPastTruncation` are CRITICAL, `truncatedUnderMapping` HIGH. Concurrent reads of a live mapping, disjoint slices included, are silent, and so is an unmap after the last use; a mapping the garbage collector dropped is no longer live. With the agent (`collections=true`) nothing needs recording (#2191): `FileChannel.map` and `truncate`, the `ByteBuffer` and `MappedByteBuffer` views, the `ByteBuffer` accessors and `force`, and `Unsafe.invokeCleaner` are woven; an accessor records only for a buffer the detector already tracks, and costs one volatile read before any mapping was woven. A woven unmap is also judged against each other thread's last woven use in the round: `unorderedUnmap` (CRITICAL) is one with neither a happens-before edge (a join, a latch, a volatile, a queue) nor a JVM lock in common with the unmap, reported even when the use had finished in time, because under another schedule the unmap lands mid-read. Hand-recorded calls are not judged for order. An unmap made through a `MethodHandle`, as netty and kafka make it, has no call site to weave and still needs `recordUnmap`.
* **Buggy Code**:
  ```java
  if (!closed) {                       // the closer flips closed and unmaps here
      return slice.getLong(0);         // SIGSEGV, or another mapping's bytes
  }
  ```
* **Fixed Code**:
  ```java
  lock.readLock().lock();              // the closer takes the write lock to unmap
  try {
      if (!closed) return slice.getLong(0);
  } finally {
      lock.readLock().unlock();
  }
  ```
* **Detect**:
  ```java
  var d = AsyncTestContext.mappedByteBufferLifecycleRaceDetector();
  d.recordMapped(path, segment, 0);
  d.recordView(segment, slice, 0);
  d.recordAccess(slice);
  ```

### 160. Coroutine Cancellation Swallowing
* **Severity**: `HIGH`
* **Trust tier**: **fact**: a finding needs a catch of a `CancellationException` while the coroutine's own `Job` reports `isCancelled()`, then a step the coroutine went on to, observed by the agent or recorded, so the evidence class is `OBSERVED` (#2192).
* **Description**: Detects a Kotlin coroutine that catches its own cancellation and goes on running (#2164). `kotlinx.coroutines.CancellationException` is `java.util.concurrent.CancellationException`, a `RuntimeException`, so `catch (e: Exception)` and `runCatching` around a suspending call catch it. A cancelled coroutine whose handler neither rethrows nor returns goes on to its retry or write, and a `while (true)` poll loop spins, every `delay` throwing at once, while `cancelAndJoin()` waits. Call `recordCaught(coroutineContext[Job], e)` in the handler, `recordRethrown(job)` where it rethrows and `recordContinued(job, step)` where the coroutine goes on. The `Job` is read through its public `isCancelled()`, so the library has no Kotlin dependency. A `CancellationException` from an awaited `Deferred` or a `supervisorScope` child, caught while the caller's own `Job` is active, is recovery and stays silent; so does another exception caught by a cancelled coroutine. One finding per step, `swallowedCancellation`, with the number of swallows and of coroutines.
* **With the agent** (`fields=true`, #2192): nothing needs recording. Every handler of a suspend function or lambda in `includes=` whose type can hold a `CancellationException` (`Exception`, `Throwable`, `RuntimeException`, `IllegalStateException` or `CancellationException` itself) hands what it caught to the library, and the woven coroutine step it ran in settles it: a step that throws rethrew it, a step that returns, suspended again or finished, went on, and so did one that catches a second time. `runCatching` is inline, so its handler is the caller's and is covered too. The finding names the handler's class and method. kotlin's and kotlinx's own handlers are not woven. `CoroutineCatchSettlingTest`, `KotlinCancellationSwallowingTest` in `consumer-fixture-langs/kotlin` and the corpus agent pair `agent_coroutineCancel_*` prove it.
* **Buggy Code**:
  ```kotlin
  while (true) {
      try { delay(100); poll() }
      catch (e: Exception) { log(e) }      // catches the cancellation too
  }
  ```
* **Fixed Code**:
  ```kotlin
  while (true) {
      try { delay(100); poll() }
      catch (e: CancellationException) { throw e }
      catch (e: Exception) { log(e) }
  }
  ```
* **Detect**:
  ```kotlin
  val d = AsyncTestContext.coroutineCancellationSwallowingDetector()
  catch (e: Exception) { d.recordCaught(coroutineContext[Job], e); log(e) }
  d.recordContinued(coroutineContext[Job], "poll loop")
  ```

### 161. Unstructured Coroutine Leak
* **Severity**: `HIGH`
* **Trust tier**: **fact**: a finding is a `Job`, from a woven `launch` or `async` or recorded, whose own `isActive()` still answers `true` after the test's teardown and a 200 ms grace, so the evidence class is `OBSERVED` (#2193).
* **Description**: Detects a Kotlin coroutine launched during the run that is still active when the run ends (#2171). `GlobalScope.launch`, a fire-and-forget `CoroutineScope(Dispatchers.IO).launch` and a detached `Job()` start no thread or executor of the test's own: the coroutine runs on kotlinx's shared dispatcher workers, so `THREAD_LEAKS` and `EXECUTOR_SHUTDOWN` see nothing while it goes on polling or writing after the test passed. Call `recordLaunched(job, site)` with the `Job` a `launch` or `async` returns. At the end of the run each job is read through its public `isActive()`; those still active get a shared grace of 200 ms in all, and those still active then are reported, one finding per launch site (`coroutineOutlivedRun`). Children of `coroutineScope` or `runBlocking` and scopes cancelled before the run ends are silent; jobs are held weakly. Under JUnit the verdict waits for the test's teardown (#2193), as `THREAD_LEAKS` does: a scope cancelled in `@AfterEach` is silent, and one cancelled in `@AfterAll` is only a prompt until `@AfterAll` has run, then judged again and gated.
* **With the agent** (`collections=true`, #2193): nothing needs recording. Every `launch` and `async` in `includes=`, and its `$default` form, hands the `Job` it returned and its call site (class, method and line) to the detector. `Job()` and `SupervisorJob()` are not followed: such a job runs nothing itself, and every coroutine under it is a `launch` or `async`. A coroutine a static initializer launches, such as a Kotlin `object`'s consumer, is not followed: it lives as long as its class. Nor is one whose `Job` has such a coroutine among its parents, launched later on a thread of the run (#2214); a kotlinx without `Job.getParent()` names no parent, so there the child is still reported unless `fields=true` weaves the step it was launched from. `CoroutineCancelledInTeardownTest` and the corpus agent pair `agent_coroutineLaunch_*` prove it.
* **Buggy Code**:
  ```kotlin
  fun start() = GlobalScope.launch {
      while (isActive) { latest = load(); delay(10) }    // nobody can stop it
  }
  ```
* **Fixed Code**:
  ```kotlin
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  fun start() = scope.launch { while (isActive) { latest = load(); delay(10) } }
  override fun close() = scope.cancel()
  ```
* **Detect**:
  ```kotlin
  val d = AsyncTestContext.unstructuredCoroutineLeakDetector()
  d.recordLaunched(refresher.start(), "PriceRefresher.start")
  ```

### 162. Kotlin Flow and Channel Concurrency
* **Severity**: `HIGH`
* **Trust tier**: **fact**: both findings are decided from emit, send, receive, close and cancel calls the agent wove or a test recorded, so the evidence class is `OBSERVED` (#2194).
* **Description**: Detects two coroutines inside `emit` on one kotlinx `FlowCollector` at once, and coroutines left inside `send` or `receive` on a `Channel` nobody closed (#2172). A collector, and the operators after it, assume one emit at a time; `coroutineScope { launch { emit(a) }; launch { emit(b) } }` or two producers sharing a hand-written collector interleave inside it. The `flow { }` builder throws on that; a custom collector or `unsafeFlow` does not. `MutableSharedFlow` and `MutableStateFlow` allow concurrent emit by contract and are exempt by type name, and so is the collector `merge` hands its flows, whose `emit` is a channel's send. A coroutine suspended in `send` on a rendezvous channel whose consumer walked away waits as a heap continuation, so `DEADLOCKS` and `BLOCKING_QUEUE` see nothing. Call `recordEmitStart(collector, job)`/`recordEmitEnd` around `emit`, `recordChannelWaitStart(channel, "send")`/`recordChannelWaitEnd` around `send` and `receive` (the end in a `finally`), and `recordChannelClosed` on `close()` or `cancel()`. `concurrentEmit` is judged when an emit starts; `stuckChannelWaiter` when the run ends, after a 200 ms grace, for open channels with waiters still inside.
* **With the agent** (`fields=true`, #2194): nothing needs recording. Every `FlowCollector.emit`, `send` and `receive` call in `includes=` is followed: a call that suspends stays open until the woven coroutine step resumes its continuation, with a value or a failure, so a coroutine suspended inside `emit` or `send` counts as inside. `close`, `cancel` and their `$default` forms mark the channel closed. A call is heard on the run's own threads (a worker, a thread it started, a task it handed off), as every agent feed is, and in a coroutine the run launched or stepped, wherever it resumes: a step on kotlinx's shared `Dispatchers.Default` or `IO` workers is lent the run its coroutine, or its nearest remembered ancestor, was built (#2205) or first stepped in, and a `runBlocking(Dispatchers.Default)` body the run whose thread it holds (#2202); a `produce`, a `launchIn` or a `flowOn` counts like a `launch`, since the start is seen inside kotlinx, and one a static initializer starts belongs to no run; an `emit` written against the concrete collector class rather than `FlowCollector` is not seen. `KotlinFlowAndChannelConcurrencyTest` (Kotlin fixture), `AgentChannelHooksTest` and the corpus agent pairs `agent_flowEmit_*` and `agent_channelSend_*` prove it both ways.
* **Buggy Code**:
  ```kotlin
  coroutineScope {
      sources.forEach { src -> launch { src.collect { sink.emit(it) } } }   // one sink, many emitters
  }
  val first = replies.receive()                                            // producer left in send
  ```
* **Fixed Code**:
  ```kotlin
  merge(*sources.toTypedArray()).collect { sink.emit(it) }                 // one emitter
  val first = replies.receive().also { replies.cancel() }
  ```
* **Detect**:
  ```kotlin
  val d = AsyncTestContext.kotlinFlowAndChannelConcurrencyDetector()
  d.recordEmitStart(sink, coroutineContext[Job])
  try { sink.emit(event) } finally { d.recordEmitEnd(sink, coroutineContext[Job]) }
  ```

### 163. Virtual Thread Native Carrier Hold
* **Severity**: `HIGH` (carrier exhaustion), `MEDIUM` (long hold), `LOW` (repeated short holds)
* **Trust tier**: **advisory** for the detector, graded per finding (`GradedFindings`, #2195): the exhaustion and the long holds are **fact**, so a `minTrust = FACT` gate still acts on them, and the repeated short holds are **advisory**. The evidence class is `OBSERVED`: with the agent the calls are woven, not recorded.
* **Description**: Detects virtual threads that hold their carrier inside blocking native calls (#2168). A virtual thread that blocks in Java parks and gives its carrier back; one that blocks inside a JNI method or an FFM downcall (`sqlite3_step`, `rocksdb_get`, `fsync`, `flock`) never parks and keeps the carrier for the whole call. `jdk.VirtualThreadPinned` fires only when a virtual thread parks, so `VIRTUAL_THREAD_PINNING` does not see it, and the wait is off-CPU, so `VIRTUAL_THREAD_CPU_BOUND` does not either. Call `recordNativeEnter(call)` before the native call and `recordNativeExit(call)` in a `finally`; calls on platform threads are ignored, since running them there is the fix. `longNativeHold` (MEDIUM) reports calls on virtual threads that took 10 ms or more, per call name; in a run of more than one round they must recur in two rounds, so a library load in round one stays silent. `nativeCarrierExhaustion` (HIGH) reports when a long hold returned while as many virtual threads had been inside native calls for 10 ms or more as there are carriers (`jdk.virtualThreadScheduler.parallelism`, or the processor count); a burst of fast calls never counts. `repeatedNativeHolds` (LOW, advisory) reports calls of 2 ms up to 10 ms that recur, at least ten times per call name and, in a run of more than one round, in two rounds: none is long, but each holds its carrier for milliseconds. The hold is wall time, so a long CPU-bound native computation reads the same, and holds the carrier just as long: `ThreadMXBean` answers -1 for a virtual thread's CPU time on JDK 21, 25 and 27 (measured for #2195), so there is nothing to split it by.

**With the agent** (`collections=true`, #2195): nothing needs recording. Every call a woven class makes to a method declared `native`, its own or another class's (read from that class's file, or inherited from a superclass outside the JDK without being redeclared), becomes an `invokedynamic` the library links to the same method, timed, and every `MethodHandle` a woven `Linker.downcallHandle` returns is handed back wrapped, so each call through it is timed wherever it is made. Both end the hold in a `finally`, so a native call that throws ends it too. Not seen: a virtual call that dispatches to a native override the caller's view of the type does not declare (sqlite-jdbc's `DB.step` reaching `NativeDB.step`; an accepted limit, #2198: wrapping the native method itself would rename it, which breaks JNA direct mapping of that class with an `UnsatisfiedLinkError`, so record such a call by hand or make it through the concrete type), the JDK's own native methods (fast and hot, and the blocking ones are not called from user code), a class file older than Java 7, and, as for every agent feed, a virtual thread that does not work for the run. `NativeCallWeavingTest`, `NativeCallTimingTest`, `NativeDowncallWeavingTest` (JDK 22+), `AgentNativeHooksTest` and the corpus agent pair `agent_jniCall_*`, a JNA direct-mapped `usleep` or `Sleep`, prove it both ways.
* **Buggy Code**:
  ```java
  try (var vts = Executors.newVirtualThreadPerTaskExecutor()) {
      vts.submit(() -> store.get(key));                // JNI call blocks in the kernel, carrier held
  }
  ```
* **Fixed Code**:
  ```java
  ExecutorService nativePool = Executors.newFixedThreadPool(4);
  vts.submit(() -> nativePool.submit(() -> store.get(key)).get());   // the virtual thread parks
  ```
* **Detect** (without the agent):
  ```java
  var d = AsyncTestContext.virtualThreadNativeCarrierHoldDetector();
  d.recordNativeEnter("store_get");
  try { return store.get(key); } finally { d.recordNativeExit("store_get"); }
  ```
