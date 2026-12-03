# Phases 17 and 19: stateful JDK objects and coordination

Part of the [Detector Catalog](../DETECTOR_CATALOG.md).

## Phase 17: Shared Stateful JDK Objects, I/O Position Races & Contention Advisories

### 111. Shared ByteBuffer Detector
* **Severity**: `HIGH`
* **Description**: Detects `Buffer`/`ByteBuffer` instances whose position-mutating operations (relative `get`/`put`, `flip()`, `rewind()`, `clear()`, `mark()`/`reset()`, single-arg `position()`/`limit()`) are performed from more than one thread. None of this cursor state is synchronized, so unsynchronized concurrent use corrupts it, producing `BufferUnderflowException`/`BufferOverflowException` or silently interleaved data. Absolute `get(int)`/`put(int, ...)` calls don't touch the cursor and are not flagged.
* **Buggy Code**:
  ```java
  ByteBuffer shared = ByteBuffer.allocate(1024);

  void readInto(ByteBuffer target) {
      shared.flip();      // mutates position/limit
      target.put(shared);  // races with another thread's flip()/get()
  }
  ```
* **Fixed Code**:
  ```java
  ByteBuffer shared = ByteBuffer.allocate(1024);

  void readInto(ByteBuffer target) {
      ByteBuffer view = shared.duplicate(); // independent position/limit, same backing storage
      view.flip();
      target.put(view);
  }
  ```

### 112. Shared CharsetEncoder/Decoder Detector
* **Severity**: `HIGH`
* **Description**: Detects `CharsetEncoder`/`CharsetDecoder` instances shared across threads. Both carry mutable internal coding state advanced by every `encode()`/`decode()` call and are documented as not thread-safe; concurrent use interleaves state transitions, garbling output or throwing `IllegalStateException`.
* **Buggy Code**:
  ```java
  private final CharsetEncoder encoder = StandardCharsets.UTF_8.newEncoder();

  ByteBuffer encode(CharBuffer text) throws CharacterCodingException {
      return encoder.encode(text); // shared coder state races across threads
  }
  ```
* **Fixed Code**:
  ```java
  ByteBuffer encode(CharBuffer text) throws CharacterCodingException {
      CharsetEncoder encoder = StandardCharsets.UTF_8.newEncoder(); // fresh per call
      return encoder.encode(text);
  }
  ```

### 113. Shared Checksum Detector
* **Severity**: `HIGH`
* **Description**: Detects `Checksum` implementations (`CRC32`, `CRC32C`, `Adler32`) shared across threads. None are thread-safe; concurrent `update()`/`getValue()`/`reset()` calls interleave updates to the same accumulator, silently producing a wrong checksum with no exception or crash.
* **Buggy Code**:
  ```java
  private final Checksum crc = new CRC32();

  long checksumOf(byte[] chunk) {
      crc.update(chunk, 0, chunk.length); // same accumulator updated by many threads
      return crc.getValue();
  }
  ```
* **Fixed Code**:
  ```java
  private final ThreadLocal<Checksum> crc = ThreadLocal.withInitial(CRC32::new);

  long checksumOf(byte[] chunk) {
      Checksum c = crc.get();
      c.reset();
      c.update(chunk, 0, chunk.length);
      return c.getValue();
  }
  ```

### 114. FileChannel Position Race Detector
* **Severity**: `HIGH`
* **Description**: Detects a `FileChannel`/`SeekableByteChannel` whose implicit (shared) position one thread sets with `position(long)` (or reads with `position()`) and then relies on in the next `read(buffer)` or `write(buffer)`, while another thread's implicit-position call can land between the two. The I/O then runs at an offset its thread did not choose: a read returns bytes from the wrong region, a write lands away from where it was aimed. `FileChannel` runs one operation involving the position at a time, so self-contained `read(buffer)` / `write(buffer)` calls with no seek before them lose nothing and are not reported on their own. The positional overloads that take an explicit offset never touch the cursor and are never flagged. Holding one lock (the channel's own monitor, or one declared through `HeldLocks`) across the seek and the I/O on every thread keeps it silent. A call that neither uses nor moves the position (`size`, `force`, `transferTo`, `transferFrom`, `map`, `lock`, `tryLock`) is not counted as one that can land between them, and a thread's seeks on up to four channels stay open side by side.
* **Buggy Code**:
  ```java
  void appendLine(FileChannel channel, ByteBuffer data) throws IOException {
      channel.position(channel.size()); // implicit shared cursor
      channel.write(data);              // races with concurrent writers on the same channel
  }
  ```
* **Fixed Code**:
  ```java
  void appendLine(FileChannel channel, ByteBuffer data, long offset) throws IOException {
      channel.write(data, offset); // positional write, never touches the shared cursor
  }
  ```

### 115. Shared Iterator Detector
* **Severity**: `HIGH`
* **Description**: Detects a single `Iterator`/`ListIterator`/`Spliterator` instance driven from more than one thread. An iterator carries mutable cursor state confined to the thread that obtained it, regardless of whether the backing collection is itself thread-safe; racing `hasNext()`/`next()`/`remove()` calls on the same instance skip or duplicate elements, throw a spurious `NoSuchElementException`, or corrupt the underlying structure. A `java.util.StringTokenizer` and a `java.text.BreakIterator` hold the same kind of cursor; with the agent (`collections=true`) every call on one is recorded here without instrumentation, so one held in a field and used by several threads is reported (#1322, since 1.14.4). Since #1309 the same holds for any `Iterator` a woven class steps through `hasNext`, `next` or `remove`, the for-each included: one iterator stepped by several threads is reported, one per thread is not. A `hasNext` that answers `false` is not recorded, since libraries share one stateless empty iterator with every caller. It costs a woven for-each about 1.1 KB for the iterator's state, once per loop, and nothing per element (`IteratorHookAllocationTest`). A `ListIterator`'s `previous` family and a `Spliterator` are still recorded by hand. An iterator class outside the JDK that keeps its cursor in an atomic or volatile field, with no field that is neither final nor volatile, was written to be shared and is not reported, as Vert.x's `ConcurrentCyclicSequence` is not (#1602); a JDK iterator is always judged.
* **Buggy Code**:
  ```java
  Iterator<String> it = sharedList.iterator();

  void consume() { // called concurrently from multiple worker threads
      while (it.hasNext()) {
          process(it.next()); // races on shared cursor state
      }
  }
  ```
* **Fixed Code**:
  ```java
  void consume() {
      Iterator<String> it = sharedList.iterator(); // each thread obtains its own
      while (it.hasNext()) {
          process(it.next());
      }
  }
  ```

### 116. High-Contention Atomic Detector
* **Severity**: `LOW`
* **Description**: An advisory (non-correctness) detector for hot compare-and-swap loops on a shared `AtomicLong`/`AtomicInteger`/`AtomicReference` that would perform better as a `LongAdder`/`LongAccumulator`. Under heavy contention, every writer spins against the same memory location and the CAS failure rate climbs, collapsing throughput; striped accumulators avoid this for pure counters/statistics.
* **Buggy Code**:
  ```java
  private final AtomicLong counter = new AtomicLong();

  void recordHit() { // called from hundreds of threads; high CAS failure rate
      counter.incrementAndGet();
  }
  ```
* **Fixed Code**:
  ```java
  private final LongAdder counter = new LongAdder(); // striped cells reduce CAS contention

  void recordHit() {
      counter.increment();
  }

  long total() { return counter.sum(); }
  ```

### 117. Shared JSON Mapper Reconfiguration Detector
* **Severity**: `HIGH`
* **Description**: Detects a serializer/mapper (Jackson `ObjectMapper`, a Gson built via `GsonBuilder`, or similar) being reconfigured (`configure`, `registerModule`, builder-style setters) while another thread uses it. Read/write operations are typically safe once configured, but a configuration mutation racing with an in-flight (de)serialization can corrupt output intermittently or throw out of an internal cache. Inside an `@AsyncTest` a reconfiguration is reported when any other thread uses the mapper in the same invocation round, before or after it, since the round's workers run together; outside a run only a use recorded before it counts. The correct "configure fully, then publish" pattern is never flagged.
* **Buggy Code**:
  ```java
  static final ObjectMapper MAPPER = new ObjectMapper();

  String serialize(Object o) throws IOException {
      MAPPER.registerModule(new JavaTimeModule()); // reconfiguring a mapper already in use
      return MAPPER.writeValueAsString(o);
  }
  ```
* **Fixed Code**:
  ```java
  static final ObjectMapper MAPPER = new ObjectMapper()
          .registerModule(new JavaTimeModule()); // configure fully before publishing/sharing

  String serialize(Object o) throws IOException {
      return MAPPER.writeValueAsString(o);
  }
  ```

## Phase 19: Executor / Future / Latch Coordination (1.7.0+)

Three detectors that shipped implemented and unit-tested but unwired until 1.7.0 — no
`DetectorType`, no config flag, no registry field, so a real `@AsyncTest` never constructed
them. Now part of `detectAll` like every other detector.

### 118. Latch Misuse Detector
* **Severity**: `HIGH`
* **Description**: A `CountDownLatch` that is awaited but never counted down to zero (the
  awaiting thread blocks forever), or a latch that starts at two or more counted down more times
  than its initial count. Extra calls do nothing past zero, so they are only a hint (`PROMPT`, HIGH):
  a bug if each call stands for one arrival, harmless if several places send one signal (#1767). A
  latch that starts at one cannot open too early and is not reported for it. A latch at zero when the run ends
  is not missing a `countDown()`, whoever made it, even when every recorded await timed out (#1501).
  With the agent attached, a timed await that timed out and whose `false` falls straight into the
  caller's own handling (`if (!latch.await(..))`, `while (!stop.await(..))`) is withdrawn (`recordTimedAwaitHandled`): that caller handles the timeout (#1501).
* **Usage**:
  ```java
  var d = AsyncTestContext.latchMisuseDetector();
  d.registerLatch(latch, "workers-done", 2);
  d.recordAwait(latch);
  d.recordCountDown(latch);      // only 1 of 2 → flagged
  ```

### 119. Executor Deadlock Detector
* **Severity**: `CRITICAL`
* **Description**: Self-deadlock in a bounded or single-thread executor: tasks already
  running on the pool wait on sibling tasks submitted to that same pool, so no thread is
  ever free to run the siblings.
* **Usage**:
  ```java
  var d = AsyncTestContext.executorDeadlockDetector();
  d.registerExecutor(pool, "single-thread", 1);
  d.recordTaskSubmitted(pool);
  d.recordTaskStarted(pool);
  d.recordWaitingOnSibling(pool);   // pool saturated + waiting → flagged
  d.recordSiblingWaitEnded(pool);   // the wait is over (or: this thread's recordTaskCompleted)
  ```
  Only waits open at the same moment count against the pool, so waits that took turns never add
  up to a full pool.

### 120. Future Blocking Detector
* **Severity**: `CRITICAL`
* **Description**: A task blocks on `Future.get()` (or similar) from inside the same
  bounded pool that owns the future, consuming a worker thread while it waits — thread
  starvation that degrades into deadlock as the pool saturates.
* **Usage**:
  ```java
  var d = AsyncTestContext.futureBlockingDetector();
  d.registerExecutor(pool, "worker-pool", 2);
  d.recordTaskStarted(pool);
  d.recordBlockingWait(pool);
  d.recordBlockingWaitEnded(pool);  // the future completed (or: this thread's recordTaskCompleted)
  ```
  Reported when every worker is blocked at the same moment while tasks are still queued.
