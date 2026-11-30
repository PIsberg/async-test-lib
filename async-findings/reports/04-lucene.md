# Apache Lucene 10.6.0: IndexWriter.addDocument under @AsyncTest

**Verdict:** no invariant violated. The four detector findings are unverified: one is a lock-order inversion with no reachable cycle by my reading of the source, two are likely false positives from class-initialisation publication, and one atomic signal is unlocalised.

## How @AsyncTest was used

Probe: `async-findings/probes/lucene/src/test/java/com/example/LuceneConcurrentAddProbeTest.java`.

- Index: `ByteBuffersDirectory` with an `IndexWriter` on `WhitespaceAnalyzer`, built in `@BeforeEach`.
- Body: one document with a random `StringField` id, `writer.addDocument(doc)`, then `added.incrementAndGet()`.
- `@AfterEach`: `commit()`, open a reader, and assert `numDocs() == added`.
- Annotation: `@AsyncTest(threads = 6, invocations = 100, detectAll = true)`.
- Agent: `includes=com.example;org.apache.lucene`.

## Output

Run on the latest main build (`e978994f7`). The test passed: no document was lost. The detector output was:

```
LOCK ORDERING VIOLATIONS DETECTED:
  - Lock pair {DocumentsWriterPerThreadPool@1, ReentrantLock@1..6} acquired in different orders
    (pool -> ReentrantLock and ReentrantLock -> pool), six pairs in all.

ATOMICITY VIOLATIONS DETECTED (PROMPT):
  - FieldType.omitNorms: mixed read/write compound access across 6 threads; TOCTOU windows on 6 threads
  - FieldType.frozen: set to one constant by one thread and read by another with no lock and no happens-before edge

AtomicNonAtomicUpdateDetector (PROMPT, HIGH):
  - Atomic@1: 494 check-then-update sequence(s)
```

## Analysis

### Lock ordering (detector name not printed in the output)

Read from `lucene-core-10.6.0-sources.jar` (`DocumentsWriterPerThreadPool.java`):

- Pool methods `newWriter()`, `checkout()`, `size()`, `iterator()` are `synchronized` on the pool.
- `newWriter()` locks the new writer with `dwpt.lock()` while holding the pool monitor (line 103, commented "so nobody else will get this DWPT"). That writer is brand new, so no other thread can hold it. This acquire cannot block.
- `checkout()` is `synchronized` and asserts `perThread.isHeldByCurrentThread()`, so callers take the writer lock first. That is the reverse order.
- `getAndLock()` and `filterAndLock()` take writer locks with `tryLock` or outside the pool monitor. The comment at line 191 says the `tryLock` is there so that `getAndLock` cannot pull a writer out of the pool while another thread holds it.

So the inversion is real, but I found no cycle in which two threads each block on a lock the other holds. The detector cannot tell a fresh writer from a shared one, so it reports the pair. This is a reading, not a demonstrated result.

### FieldType.omitNorms and FieldType.frozen (AtomicityValidator, PROMPT)

- `StringField` sets `TYPE_NOT_STORED.setOmitNorms(true)` and calls `TYPE_NOT_STORED.freeze()`, and the same for `TYPE_STORED`, only in its static initialiser (lines 36 to 45).
- Class initialisation happens-before every use of the class, so these writes are published to all threads. The detector does not model that, so both `omitNorms` and `frozen` look unguarded to it.
- Reads of `omitNorms` and `frozen` after that are reads of an already-published object. I read this as a false positive. It was not reproduced with a control.

### AtomicNonAtomicUpdateDetector (Atomic@1, 494 sequences)

Not localised. The output gives only `Atomic@1`. The Lucene counter that the probe exercises was not identified, and no ablation was run. This is the same unlocalised kind of signal as the commons-pool2 atomic finding.

## Fix

- In Lucene: none. The probe's invariant held, and no Lucene defect was shown.
- In async-test-lib, for the lock ordering: the lock-order rule should not treat a lock acquired on an object before it is shared as an ordering edge. Proposal only, not tested.
- In async-test-lib, for `FieldType.omitNorms` and `FieldType.frozen`: writes that happen in a static initialiser should count as safely published. Proposal only, not tested. The gate is invariant 10: a buggy subject with an unlocked volatile-less write from two threads must still report, and a class whose flag is set only in its static initialiser must go silent.
- For the atomic signal: a per-field trace, as for the pool. Not done.
