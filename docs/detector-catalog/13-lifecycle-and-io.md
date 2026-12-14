# Phase 27: resource lifecycle, I/O and context hand-off

Part of the [Detector Catalog](../DETECTOR_CATALOG.md).

Detectors for the edges of a resource's life and for the work that crosses threads with it: a
close racing the operations it ends, and the hand-offs that lose what travelled with the task.
Each is backed by a pair in `DetectorAccuracyEvalTest` and the corpus recording lane: the buggy
shape fires, the correctly guarded twin stays silent.

## Phase 27: Resource Lifecycle (1.16.0+)

### 150. Concurrent Close Race
* **Severity**: `HIGH`
* **Trust tier**: **fact**: the detector judges the operation and teardown spans the test recorded, so the evidence class is `ASSERTED` and the row cannot rise above FACT. A finding says the recorded spans overlapped across threads; whether the resource tolerates that is the reader's call.
* **Description**: Detects a resource whose `close()` races its own operations or a second `close()` on another thread (#2162). A shared `AutoCloseable` that frees a native handle, a buffer or a connection usually guards its teardown with a plain `boolean closed`, which two threads both read as `false`: both free the handle (LmdbJava's `Env.close()`, async-findings #1991), an operation still in flight reads what the close is freeing (Apache CXF's `contentLength()` racing `close()`, #1995), or an operation starts after another thread's close returned (Axon delivering to a closed stream, #1893). The test, or the resource, records where each operation and the teardown begin and end: `recordOperationStart(resource, name)` once the operation has passed the resource's open check, `recordOperationEnd(resource)`, and `recordCloseStart(resource)` / `recordCloseEnd(resource)` around the part of `close()` that actually tears down, after the caller has won whatever gate makes close idempotent. Each record takes a number from one sequence, and a round's records are replayed in that order when the round ends, so no clock decides anything. Four findings: `concurrentClose` (a teardown started while another thread's was running), `doubleClose` (a teardown ran after another thread's had finished), `useDuringClose` (an operation and a teardown overlapped on two threads, whichever started first) and `useAfterClose` (an operation started after another thread's teardown finished). It errs toward silence: records on one thread never pair with each other, so a `close()` that flushes through the resource's own operations, or a thread closing twice, is not reported; records from two rounds never pair, since the runner orders rounds; the loser of an `AtomicBoolean` gate records nothing; and past 4,096 records per resource in a round the rest are dropped, counted in `droppedEvents()`. A resource closed on purpose to unblock a reader, such as a `Socket` closed under a blocked `read()`, overlaps by design: leave that operation unrecorded. There is no agent feed yet: a woven `close()` call site cannot tell a gated close from an unguarded one, so it would fire on the safe twin.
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
* **Trust tier**: **fact**: the detector judges the borrows, returns and uses the test recorded, so the evidence class is `ASSERTED` and the row cannot rise above FACT.
* **Description**: Detects a pooled object used after it went back to its pool, returned twice, or lent to two borrowers at once (#2163). A pool lends each object to one borrower at a time, which is the only thing that makes the object safe to use without a lock. A caller that keeps using a connection after returning it interleaves with the next borrower; a caller that returns an object twice (once in a `finally`, once on an error path) leaves it in a queue-backed pool's idle queue twice, so the next two borrowers both get it. commons-pool2's `GenericObjectPool` refuses the second return itself; hand-rolled pools and the callers of any pool do not, and Agroal's session borrowing across rounds (async-findings #1896) was caught only by a hand-written invariant. Record `recordBorrowed(pool, x)` when a borrower takes the object, `recordReturned(pool, x)` once the pool has accepted it back (a pool that ignores a second return records nothing, which keeps it silent), and `recordUse(x, name)` where a thread operates on it. Each object's lease is advanced under the object's own lock as each record arrives and outlives a round, as the pool does, so record a return before the object goes back where the next borrower can take it: recorded after, a correct pool's next borrow can arrive first and read as a dual lease. `dualActiveLease` is a borrow while the object is still lent, `doubleReturn` a return while it is already back after a lease, `useAfterReturn` a use while it is back in the pool, or by the thread that returned it while a later borrower holds it. It errs toward silence: a use by a helper the holder handed the object to inside its lease is not reported, a first return with no borrow is a pool filling itself, and an object whose first record is a use is not tracked. There is no agent feed: the woven `borrowObject` and `returnObject` calls reach commons-pool2, which already refuses both protocol violations, and a use after return needs every access to the pooled object (#2183).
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
