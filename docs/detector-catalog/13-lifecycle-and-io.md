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
