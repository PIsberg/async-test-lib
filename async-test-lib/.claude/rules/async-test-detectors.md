---
paths: ["**/diagnostics/**"]
---

## Conventions for every detector in this package

These hold for all 179 detectors and are therefore stated once here rather than restated as a
per-class `@AITestDriven` annotation — one annotation per detector cost one `<element>` line each
in the always-loaded `<scoped_rules>` index of `CLAUDE.md`.

- **Tests are mandatory.** A change to `XDetector.java` requires a matching change to
  `src/test/java/se/deversity/asynctest/diagnostics/XDetectorTest.java`. JUnit 5, 80% coverage goal.
- **Thread-safe by construction.** Detector state is shared across the N×M worker threads. Use
  `ConcurrentHashMap` / `ConcurrentHashMap.newKeySet()` / `LongAdder`; never a bare `HashMap` or a
  non-final lock target.
- **Allocation-free on the record path.** `recordX(...)` runs inside the contended region. Use
  get-then-`computeIfAbsent`, and do not allocate when state already exists for a key. The `get`
  takes `IdentityKey.lookup(x)`, the thread's reused key, not a `new IdentityKey(x)` per call
  (#812). Add thread ids with `SelfGuard.addThreadId`, not `Set<Long>.add`, which boxes on every
  call.

Detectors that carry additional guarantees (an explicit thread-safety strategy, a security aspect,
a performance budget) are annotated individually and appear below.

<!-- VIBETAGS-START -->
# Rules for async-test-detectors

## Performance Constraints

### se.deversity.asynctest.diagnostics.SiteCapture
- **Rule**: Optimal complexity required. O(n^2) is forbidden on hot paths.
- **Constraint**: Called from detector recordAccess paths; do not allocate when a site is already captured for a given key.

## Test-Driven Requirements
- **Rule**: Changes MUST be accompanied by a matching test update.
- **Coverage Goal**: 80%
- **Frameworks**: JUNIT_5

### se.deversity.asynctest.diagnostics.AlienCallUnderLockDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/AlienCallUnderLockDetectorTest.java

### se.deversity.asynctest.diagnostics.AsyncContextPropagationLossDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/AsyncContextPropagationLossDetectorTest.java

### se.deversity.asynctest.diagnostics.AtomicReferenceValueIdentityCasDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/AtomicReferenceValueIdentityCasDetectorTest.java

### se.deversity.asynctest.diagnostics.BlockingCleanerActionDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/BlockingCleanerActionDetectorTest.java

### se.deversity.asynctest.diagnostics.BlockingIoUnderLockDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/BlockingIoUnderLockDetectorTest.java

### se.deversity.asynctest.diagnostics.BlockingOnNonBlockingThreadDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/BlockingOnNonBlockingThreadDetectorTest.java

### se.deversity.asynctest.diagnostics.CleanerSelfReferenceLeakDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/CleanerSelfReferenceLeakDetectorTest.java

### se.deversity.asynctest.diagnostics.CompletableFutureBlockingCallbackDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/CompletableFutureBlockingCallbackDetectorTest.java

### se.deversity.asynctest.diagnostics.CompletableFutureCancellationPropagationDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/CompletableFutureCancellationPropagationDetectorTest.java

### se.deversity.asynctest.diagnostics.CompletableFutureCombinatorMisuseDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/CompletableFutureCombinatorMisuseDetectorTest.java

### se.deversity.asynctest.diagnostics.CompletableFutureCompleteUnderLockDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/CompletableFutureCompleteUnderLockDetectorTest.java

### se.deversity.asynctest.diagnostics.CompletableFutureCompletionRaceDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/CompletableFutureCompletionRaceDetectorTest.java

### se.deversity.asynctest.diagnostics.CompletableFutureObtrudeDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/CompletableFutureObtrudeDetectorTest.java

### se.deversity.asynctest.diagnostics.ConcurrentCloseRaceDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/ConcurrentCloseRaceDetectorTest.java

### se.deversity.asynctest.diagnostics.ConcurrentMapBlockingComputeDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/ConcurrentMapBlockingComputeDetectorTest.java

### se.deversity.asynctest.diagnostics.ConfinedArenaThreadEscapeDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/ConfinedArenaThreadEscapeDetectorTest.java

### se.deversity.asynctest.diagnostics.CoroutineCancellationSwallowingDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/CoroutineCancellationSwallowingDetectorTest.java

### se.deversity.asynctest.diagnostics.DaemonThreadHygieneDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/DaemonThreadHygieneDetectorTest.java

### se.deversity.asynctest.diagnostics.DeadlineOutlivedMutationDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/DeadlineOutlivedMutationDetectorTest.java

### se.deversity.asynctest.diagnostics.DiscardedTaskFutureDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/DiscardedTaskFutureDetectorTest.java

### se.deversity.asynctest.diagnostics.FileChannelPositionRaceDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/FileChannelPositionRaceDetectorTest.java

### se.deversity.asynctest.diagnostics.FileCheckThenActDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/FileCheckThenActDetectorTest.java

### se.deversity.asynctest.diagnostics.FinalFieldMutationDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/FinalFieldMutationDetectorTest.java

### se.deversity.asynctest.diagnostics.FlowPublisherConcurrencyDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/FlowPublisherConcurrencyDetectorTest.java

### se.deversity.asynctest.diagnostics.HighContentionAtomicDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/HighContentionAtomicDetectorTest.java

### se.deversity.asynctest.diagnostics.IntrinsicMonitorOnSynchronizerDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/IntrinsicMonitorOnSynchronizerDetectorTest.java

### se.deversity.asynctest.diagnostics.JdbcConnectionSharedDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/JdbcConnectionSharedDetectorTest.java

### se.deversity.asynctest.diagnostics.KotlinFlowAndChannelConcurrencyDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/KotlinFlowAndChannelConcurrencyDetectorTest.java

### se.deversity.asynctest.diagnostics.KotlinMutexReentrancyDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/KotlinMutexReentrancyDetectorTest.java

### se.deversity.asynctest.diagnostics.LambdaLostUpdateDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/LambdaLostUpdateDetectorTest.java

### se.deversity.asynctest.diagnostics.LazyCollectionMisuseDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/LazyCollectionMisuseDetectorTest.java

### se.deversity.asynctest.diagnostics.LazyConstantMisuseDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/LazyConstantMisuseDetectorTest.java

### se.deversity.asynctest.diagnostics.LockSupportMisuseDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/LockSupportMisuseDetectorTest.java

### se.deversity.asynctest.diagnostics.LockUpgradeDeadlockDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/LockUpgradeDeadlockDetectorTest.java

### se.deversity.asynctest.diagnostics.MappedByteBufferLifecycleRaceDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/MappedByteBufferLifecycleRaceDetectorTest.java

### se.deversity.asynctest.diagnostics.NioAsyncChannelConcurrencyDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/NioAsyncChannelConcurrencyDetectorTest.java

### se.deversity.asynctest.diagnostics.NioFileLockConcurrencyDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/NioFileLockConcurrencyDetectorTest.java

### se.deversity.asynctest.diagnostics.NioSelectorConcurrencyDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/NioSelectorConcurrencyDetectorTest.java

### se.deversity.asynctest.diagnostics.NonAtomicConcurrentMapUpdateDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/NonAtomicConcurrentMapUpdateDetectorTest.java

### se.deversity.asynctest.diagnostics.NonParallelCapableClassLoaderDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/NonParallelCapableClassLoaderDetectorTest.java

### se.deversity.asynctest.diagnostics.NotifyWithoutMonitorDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/NotifyWithoutMonitorDetectorTest.java

### se.deversity.asynctest.diagnostics.PlatformThreadPerTaskDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/PlatformThreadPerTaskDetectorTest.java

### se.deversity.asynctest.diagnostics.PooledObjectUseAfterReturnDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/PooledObjectUseAfterReturnDetectorTest.java

### se.deversity.asynctest.diagnostics.ProcessStreamStarvationDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/ProcessStreamStarvationDetectorTest.java

### se.deversity.asynctest.diagnostics.RecordMutableComponentLeakDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/RecordMutableComponentLeakDetectorTest.java

### se.deversity.asynctest.diagnostics.ScopeConfigurationMisuseDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/ScopeConfigurationMisuseDetectorTest.java

### se.deversity.asynctest.diagnostics.ScopeJoinerMisuseDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/ScopeJoinerMisuseDetectorTest.java

### se.deversity.asynctest.diagnostics.ScopeResultEscapeDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/ScopeResultEscapeDetectorTest.java

### se.deversity.asynctest.diagnostics.SharedByteBufferDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/SharedByteBufferDetectorTest.java

### se.deversity.asynctest.diagnostics.SharedCharsetCoderDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/SharedCharsetCoderDetectorTest.java

### se.deversity.asynctest.diagnostics.SharedChecksumDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/SharedChecksumDetectorTest.java

### se.deversity.asynctest.diagnostics.SharedDeflaterDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/SharedDeflaterDetectorTest.java

### se.deversity.asynctest.diagnostics.SharedIteratorDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/SharedIteratorDetectorTest.java

### se.deversity.asynctest.diagnostics.SharedJsonMapperReconfigDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/SharedJsonMapperReconfigDetectorTest.java

### se.deversity.asynctest.diagnostics.SharedKdfDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/SharedKdfDetectorTest.java

### se.deversity.asynctest.diagnostics.SharedMemorySegmentRaceDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/SharedMemorySegmentRaceDetectorTest.java

### se.deversity.asynctest.diagnostics.SharedMessageDigestDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/SharedMessageDigestDetectorTest.java

### se.deversity.asynctest.diagnostics.SharedSecureRandomDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/SharedSecureRandomDetectorTest.java

### se.deversity.asynctest.diagnostics.SharedServiceLoaderDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/SharedServiceLoaderDetectorTest.java

### se.deversity.asynctest.diagnostics.SharedSplittableRandomDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/SharedSplittableRandomDetectorTest.java

### se.deversity.asynctest.diagnostics.SharedSslEngineDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/SharedSslEngineDetectorTest.java

### se.deversity.asynctest.diagnostics.SharedStatefulCryptoDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/SharedStatefulCryptoDetectorTest.java

### se.deversity.asynctest.diagnostics.ShutdownHookMisuseDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/ShutdownHookMisuseDetectorTest.java

### se.deversity.asynctest.diagnostics.SpuriousWakeupDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/SpuriousWakeupDetectorTest.java

### se.deversity.asynctest.diagnostics.StaticInitDeadlockDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/StaticInitDeadlockDetectorTest.java

### se.deversity.asynctest.diagnostics.ThisEscapeDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/ThisEscapeDetectorTest.java

### se.deversity.asynctest.diagnostics.ThreadContextClassLoaderLeakDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/ThreadContextClassLoaderLeakDetectorTest.java

### se.deversity.asynctest.diagnostics.ThreadLocalCacheDegradationDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/ThreadLocalCacheDegradationDetectorTest.java

### se.deversity.asynctest.diagnostics.ThreadLocalRandomMisuseDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/ThreadLocalRandomMisuseDetectorTest.java

### se.deversity.asynctest.diagnostics.TryLockMisuseDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/TryLockMisuseDetectorTest.java

### se.deversity.asynctest.diagnostics.UnmodifiableViewBackingMutationDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/UnmodifiableViewBackingMutationDetectorTest.java

### se.deversity.asynctest.diagnostics.UnreachableMaxPoolSizeDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/UnreachableMaxPoolSizeDetectorTest.java

### se.deversity.asynctest.diagnostics.UnstructuredCoroutineLeakDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/UnstructuredCoroutineLeakDetectorTest.java

### se.deversity.asynctest.diagnostics.VarHandleNonAtomicUpdateDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/VarHandleNonAtomicUpdateDetectorTest.java

### se.deversity.asynctest.diagnostics.VirtualThreadMonitorSerializationDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/VirtualThreadMonitorSerializationDetectorTest.java

### se.deversity.asynctest.diagnostics.VirtualThreadNativeCarrierHoldDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/VirtualThreadNativeCarrierHoldDetectorTest.java

### se.deversity.asynctest.diagnostics.VirtualThreadPoolingDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/VirtualThreadPoolingDetectorTest.java

### se.deversity.asynctest.diagnostics.VirtualThreadResourceSaturationDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/VirtualThreadResourceSaturationDetectorTest.java

### se.deversity.asynctest.diagnostics.WeakHashMapSharedDetector
- **Test Location**: src/test/java/se/deversity/asynctest/diagnostics/WeakHashMapSharedDetectorTest.java

## Thread-Safety Guarantee

### se.deversity.asynctest.diagnostics.AlienCallUnderLockDetector
- **Strategy**: OTHER
- **Note**: Open brackets live in a ThreadLocal stack, so each is touched only by its own thread; a round epoch in an AtomicInteger, bumped in markInvocationStart, makes every older stack stale without touching another thread's. Findings are tallies per lock in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector, each updated under its own monitor.

### se.deversity.asynctest.diagnostics.AsyncContextPropagationLossDetector
- **Strategy**: OTHER
- **Note**: Per-task state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector, its hand-off snapshot and read keys changed under the state's own monitor; findings are tallied per key and issue in a ConcurrentHashMap, each tally under its own monitor.

### se.deversity.asynctest.diagnostics.AtomicReferenceValueIdentityCasDetector
- **Strategy**: OTHER
- **Note**: What was in a reference is a concurrent identity set, and has to be recorded before the store that puts it there or takes it out: recorded after, another thread's correct retry could fail on it before it is known.

### se.deversity.asynctest.diagnostics.BlockingCleanerActionDetector
- **Strategy**: OTHER
- **Note**: Findings are a ConcurrentHashMap from call and place to a LongAdder, bounded by MAX_FINDINGS. The watched action a thread is running lives in a ThreadLocal, touched only by that thread, behind an AtomicInteger that lets every other woven call return after one read. The synchronized blocks being entered are a ConcurrentHashMap by thread; analyze() asks the JVM what each thread waits for.

### se.deversity.asynctest.diagnostics.BlockingIoUnderLockDetector
- **Strategy**: OTHER
- **Note**: Per-lock state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector; the call count is a LongAdder, threads a concurrent set filled through SelfGuard.addThreadId, operations a ConcurrentHashMap key set, and the queued-waiter flag an AtomicBoolean.

### se.deversity.asynctest.diagnostics.BlockingOnNonBlockingThreadDetector
- **Strategy**: OTHER
- **Note**: Findings in a concurrent set keyed by thread, kind and operation; classification reads the calling thread's own object only.

### se.deversity.asynctest.diagnostics.CleanerSelfReferenceLeakDetector
- **Strategy**: OTHER
- **Note**: Findings are a ConcurrentHashMap, bounded by MAX_KEPT, from what was found to a count and the last registration. That one holds its action strongly, as the Cleaner does, and the registered object only weakly: a reference to it would be the very leak this reports.

### se.deversity.asynctest.diagnostics.CompletableFutureBlockingCallbackDetector
- **Strategy**: OTHER
- **Note**: ThreadLocal tracks active callbacks; ConcurrentHashMap stores violations.

### se.deversity.asynctest.diagnostics.CompletableFutureCancellationPropagationDetector
- **Strategy**: OTHER
- **Note**: One ConcurrentHashMap entry per pipeline; events go on copy-on-write lists and carry an atomically issued sequence number, so ordering never depends on a wall clock.

### se.deversity.asynctest.diagnostics.CompletableFutureCombinatorMisuseDetector
- **Strategy**: OTHER
- **Note**: ConcurrentHashMap keyed on the combined future's identity; constituent and await events are copy-on-write lists carrying atomically issued sequence numbers, so the before/after comparison never depends on a wall clock.

### se.deversity.asynctest.diagnostics.CompletableFutureCompleteUnderLockDetector
- **Strategy**: OTHER
- **Note**: Per-lock state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector: a ConcurrentHashMap from finding to a LongAdder, bounded by MAX_FINDINGS. The completions a thread is inside of are a linked stack in a ThreadLocal, so each is touched only by its own thread, behind a volatile flag that never goes back: in a JVM that completed nothing under a lock a woven call pays one read.

### se.deversity.asynctest.diagnostics.CompletableFutureCompletionRaceDetector
- **Strategy**: OTHER
- **Note**: ConcurrentHashMap keyed on future identity; per-future attempt list is copy-on-write and the sequence counter is atomic, so concurrent recorders never lose an attempt.

### se.deversity.asynctest.diagnostics.CompletableFutureObtrudeDetector
- **Strategy**: OTHER
- **Note**: ConcurrentHashMap stores state per CF instance.

### se.deversity.asynctest.diagnostics.ConcurrentCloseRaceDetector
- **Strategy**: OTHER
- **Note**: Per-resource state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector; records go on a ConcurrentLinkedQueue bounded by an AtomicInteger, each numbered from one AtomicLong, and are replayed in that order only after the round's workers have finished (markInvocationStart) or on a copy (analyze), so pairing never depends on a clock.

### se.deversity.asynctest.diagnostics.ConcurrentMapBlockingComputeDetector
- **Strategy**: OTHER
- **Note**: Per-map state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector: threads a concurrent set filled through SelfGuard.addThreadId, findings a ConcurrentHashMap from call and place to a LongAdder, bounded by MAX_FINDINGS. The function a thread is running lives in a ThreadLocal, and in an identity map a thread that lets go of a monitor reads: it reads the volatile monitor the function announced and adds to a concurrent set, nothing else. Both entries end with the function. A volatile flag that never goes back stands before all of it, so a woven call in a JVM that watched no map returns after one read.

### se.deversity.asynctest.diagnostics.ConfinedArenaThreadEscapeDetector
- **Strategy**: OTHER
- **Note**: Per-segment and per-arena state in ConcurrentHashMap; thread sets are ConcurrentHashMap.newKeySet(); counters are LongAdder. The reflective Method handles are resolved once into immutable statics and are themselves thread-safe.

### se.deversity.asynctest.diagnostics.CoroutineCancellationSwallowingDetector
- **Strategy**: OTHER
- **Note**: Per-coroutine state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector, changed under the state's own monitor; the isCancelled() method of each Job class is resolved once in a ClassValue (KotlinJobs); findings are tallies per step in a ConcurrentHashMap, each under its own monitor.

### se.deversity.asynctest.diagnostics.DaemonThreadHygieneDetector
- **Strategy**: OTHER
- **Note**: Per-thread access map is a ConcurrentHashMap; first-registration-wins via putIfAbsent.

### se.deversity.asynctest.diagnostics.DeadlineOutlivedMutationDetector
- **Strategy**: OTHER
- **Note**: Per-attempt state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector, its expiry and watched future changed under the state's own monitor; late writes are tallied per target in a ConcurrentHashMap, each tally under its own monitor.

### se.deversity.asynctest.diagnostics.DiscardedTaskFutureDetector
- **Strategy**: SYNCHRONIZED
- **Note**: The followed submissions are one list guarded by one monitor, so a submission is compared with exactly the ones recorded before it; whether any is followed is a volatile flag read without it, and each submission's flags are volatile and only ever set. The invokeAll calls in progress are a second list under the same monitor; each counts its tasks in atomics that only grow.

### se.deversity.asynctest.diagnostics.FileChannelPositionRaceDetector
- **Strategy**: OTHER
- **Note**: Per-instance state in ConcurrentHashMap with get-then-computeIfAbsent hot path; thread-id/name sets are ConcurrentHashMap.newKeySet() and track only implicit-position accessors.

### se.deversity.asynctest.diagnostics.FileCheckThenActDetector
- **Strategy**: OTHER
- **Note**: Events of the current round go on a ConcurrentLinkedQueue bounded by an AtomicInteger, each numbered from one AtomicLong. A round is judged on the runner thread in markInvocationStart, after its workers finished, or on a copy in analyze(); findings are counters in a ConcurrentHashMap.

### se.deversity.asynctest.diagnostics.FinalFieldMutationDetector
- **Strategy**: OTHER
- **Note**: Per-field state in ConcurrentHashMap with get-then-computeIfAbsent hot path; thread-id/name sets are ConcurrentHashMap.newKeySet().

### se.deversity.asynctest.diagnostics.FlowPublisherConcurrencyDetector
- **Strategy**: OTHER
- **Note**: Per-instance state in ConcurrentHashMap with get-then-computeIfAbsent hot path; thread-id/name sets are ConcurrentHashMap.newKeySet(); counters are LongAdder / AtomicInteger with a CAS high-water mark.

### se.deversity.asynctest.diagnostics.HighContentionAtomicDetector
- **Strategy**: OTHER
- **Note**: Per-instance state in ConcurrentHashMap with get-then-computeIfAbsent hot path; counters are LongAdder; thread-id/name sets are ConcurrentHashMap.newKeySet().

### se.deversity.asynctest.diagnostics.IntrinsicMonitorOnSynchronizerDetector
- **Strategy**: OTHER
- **Note**: Per-synchronizer state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector; thread names and operations are concurrent sets that only grow, and the API flag is volatile and only ever set, so every read is of a fact that stays true.

### se.deversity.asynctest.diagnostics.JdbcConnectionSharedDetector
- **Strategy**: OTHER
- **Note**: ConcurrentHashMap-backed JDBC-resource tracking; per-resource State holds ConcurrentHashMap.newKeySet() for accessing threads.

### se.deversity.asynctest.diagnostics.KotlinFlowAndChannelConcurrencyDetector
- **Strategy**: SYNCHRONIZED
- **Note**: Per-collector and per-channel state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector; each state's emitters in flight, overlap count, waiter counts and closed flag change only under that state's own monitor, so an emit is judged against exactly the emitters inside when it starts.

### se.deversity.asynctest.diagnostics.KotlinMutexReentrancyDetector
- **Strategy**: OTHER
- **Note**: Per-mutex state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector; the holdings are a ConcurrentLinkedDeque of weakly held Jobs, and a reentry writes its description before its count.

### se.deversity.asynctest.diagnostics.LambdaLostUpdateDetector
- **Strategy**: OTHER
- **Note**: ConcurrentHashMap keyed on lambda identity plus captured name; events are appended to a copy-on-write list. The rule groups by observed pre-value and needs no ordering. holdsLock is sampled on the recording thread at record time, which is the only place it means anything.

### se.deversity.asynctest.diagnostics.LazyCollectionMisuseDetector
- **Strategy**: OTHER
- **Note**: One state object per collection and element key in a ConcurrentHashMap, the collection keyed by its identity when the caller passes it and by its name otherwise; counters are atomics and waiter sets are concurrent. The per-thread stack of in-flight computations is an ArrayDeque per thread id, so each is touched by exactly one thread and needs no synchronisation. Dependency edges accumulate in a synchronized LinkedHashSet. Name-keyed edges are walked and dropped at each round start (markInvocationStart, #852), after the previous round's workers finished; identity-keyed edges last the run and are walked in analyze(), after it has quiesced.

### se.deversity.asynctest.diagnostics.LazyConstantMisuseDetector
- **Strategy**: OTHER
- **Note**: Per-constant state in ConcurrentHashMap with get-then-computeIfAbsent hot path; thread-id sets are ConcurrentHashMap.newKeySet(); reports are synchronized lists.

### se.deversity.asynctest.diagnostics.LockSupportMisuseDetector
- **Strategy**: OTHER
- **Note**: What a thread is doing is kept in a ThreadLocal; the threads parked with a lock held, and the findings, are concurrent maps. Nothing on the way into a park may itself park: it would use up the permit an unpark has just given the thread, and the program's own park would then wait for good. So a park is only noted before the call, without a java.util.concurrent lock, and everything else is done after it.

### se.deversity.asynctest.diagnostics.LockUpgradeDeadlockDetector
- **Strategy**: OTHER
- **Note**: ConcurrentHashMap tracks read lock ownership and violations.

### se.deversity.asynctest.diagnostics.MappedByteBufferLifecycleRaceDetector
- **Strategy**: OTHER
- **Note**: Per-buffer state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector; a view points at its root's state, and a root's unmap and truncation are changed and read under that root's own lock object. Findings are tallies in a ConcurrentHashMap, each under its own monitor.

### se.deversity.asynctest.diagnostics.NioAsyncChannelConcurrencyDetector
- **Strategy**: SYNCHRONIZED
- **Note**: Pending operations and the round's groups are lists guarded by one monitor, so a submission is judged against exactly the operations pending when it arrives; findings are tallies in a ConcurrentHashMap, each under its own monitor.

### se.deversity.asynctest.diagnostics.NioFileLockConcurrencyDetector
- **Strategy**: OTHER
- **Note**: Attempts of the current round go on a ConcurrentLinkedQueue bounded by an AtomicInteger; each attempt's FileLock link is volatile. A round is judged on the runner thread in markInvocationStart, after its workers finished, or on a copy in analyze(); judged findings are tallies in a ConcurrentHashMap, each under its own monitor.

### se.deversity.asynctest.diagnostics.NioSelectorConcurrencyDetector
- **Strategy**: OTHER
- **Note**: Events of the current round go on a ConcurrentLinkedQueue bounded by an AtomicInteger, which keeps each thread's own events in program order. A round is judged on the runner thread in markInvocationStart, after its workers finished, or on a copy in analyze(); findings are tallies in a ConcurrentHashMap, each under its own monitor.

### se.deversity.asynctest.diagnostics.NonAtomicConcurrentMapUpdateDetector
- **Strategy**: OTHER
- **Note**: Per (map,key) state in a ConcurrentHashMap with get-then-computeIfAbsent hot path; thread-id/name sets are ConcurrentHashMap.newKeySet().

### se.deversity.asynctest.diagnostics.NonParallelCapableClassLoaderDetector
- **Strategy**: OTHER
- **Note**: What is kept for a loader is in concurrent maps keyed by identity, and the loads a thread is inside of are in a ThreadLocal. No lock is taken while a load runs: the caller may hold the lock of a loader, and one of the detector's own would join the order this looks for.

### se.deversity.asynctest.diagnostics.NotifyWithoutMonitorDetector
- **Strategy**: SYNCHRONIZED
- **Note**: Attempts list mutated under a single intrinsic monitor on the list itself; sampling Thread.holdsLock requires no locking.

### se.deversity.asynctest.diagnostics.PlatformThreadPerTaskDetector
- **Strategy**: OTHER
- **Note**: Created threads accumulate in a ConcurrentLinkedQueue; probe bookkeeping in ConcurrentHashMap; counters are AtomicInteger. analyze() reads a moment-in-time snapshot and is safe to call concurrently with recording.

### se.deversity.asynctest.diagnostics.PooledObjectUseAfterReturnDetector
- **Strategy**: SYNCHRONIZED
- **Note**: Per-object state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector; each object's lease state and tallies change only under that state's own monitor, so a borrow, return or use is judged against the lease exactly as the previous record left it.

### se.deversity.asynctest.diagnostics.ProcessStreamStarvationDetector
- **Strategy**: OTHER
- **Note**: Per-process state in a ConcurrentHashMap keyed by identity, with a get-then-computeIfAbsent hot path; takers are concurrent sets; the first wait is claimed once with a CAS.

### se.deversity.asynctest.diagnostics.RecordMutableComponentLeakDetector
- **Strategy**: OTHER
- **Note**: Per-instance state in ConcurrentHashMap keyed on identity hash; the first-sight fingerprint map is populated once under computeIfAbsent and read-only afterwards; thread sets are ConcurrentHashMap.newKeySet(); tracking is capped by MAX_INSTANCES with a LongAdder drop counter.

### se.deversity.asynctest.diagnostics.ScopeConfigurationMisuseDetector
- **Strategy**: OTHER
- **Note**: One immutable-after-open state object per scope id in a ConcurrentHashMap; counters inside it are atomics. Scope lifetimes are ordered by a single AtomicLong sequence rather than the wall clock, so overlap is decided by program order and never by clock granularity or drift.

### se.deversity.asynctest.diagnostics.ScopeJoinerMisuseDetector
- **Strategy**: OTHER
- **Note**: One state object per joiner identity in a ConcurrentHashMap. The in-flight onComplete count is an atomic counter whose peak is raised with a CAS retry loop, so a peak observed under contention is never lower than the true peak. Findings are recorded as flags set from the recording threads and read once in analyze(), after the run has quiesced.

### se.deversity.asynctest.diagnostics.ScopeResultEscapeDetector
- **Strategy**: OTHER
- **Note**: One state object per scope id and per result-handle identity, both in ConcurrentHashMaps. Close and read are ordered by a single AtomicLong sequence rather than the wall clock, so 'read after close' is decided by program order and never by clock granularity. Reader thread names accumulate in a concurrent set and are read once in analyze().

### se.deversity.asynctest.diagnostics.SharedByteBufferDetector
- **Strategy**: OTHER
- **Note**: Per-instance state in ConcurrentHashMap with get-then-computeIfAbsent hot path; thread-id/name and operation sets are ConcurrentHashMap.newKeySet().

### se.deversity.asynctest.diagnostics.SharedCharsetCoderDetector
- **Strategy**: OTHER
- **Note**: Per-instance state in ConcurrentHashMap with get-then-computeIfAbsent hot path; thread-id/name sets are ConcurrentHashMap.newKeySet().

### se.deversity.asynctest.diagnostics.SharedChecksumDetector
- **Strategy**: OTHER
- **Note**: Per-instance state in ConcurrentHashMap with get-then-computeIfAbsent hot path; thread-id/name sets are ConcurrentHashMap.newKeySet().

### se.deversity.asynctest.diagnostics.SharedDeflaterDetector
- **Strategy**: OTHER
- **Note**: Per-instance state in ConcurrentHashMap with get-then-computeIfAbsent hot path; thread-id/name sets are ConcurrentHashMap.newKeySet().

### se.deversity.asynctest.diagnostics.SharedIteratorDetector
- **Strategy**: OTHER
- **Note**: Per-instance state in ConcurrentHashMap with get-then-computeIfAbsent hot path; thread-id/name sets are ConcurrentHashMap.newKeySet().

### se.deversity.asynctest.diagnostics.SharedJsonMapperReconfigDetector
- **Strategy**: OTHER
- **Note**: Per-instance state in ConcurrentHashMap with get-then-computeIfAbsent hot path; using-thread sets are ConcurrentHashMap.newKeySet(); violating mutations recorded in a CopyOnWriteArrayList.

### se.deversity.asynctest.diagnostics.SharedKdfDetector
- **Strategy**: OTHER
- **Note**: Per-instance state in ConcurrentHashMap with get-then-computeIfAbsent hot path; thread-id/name sets are ConcurrentHashMap.newKeySet().

### se.deversity.asynctest.diagnostics.SharedMemorySegmentRaceDetector
- **Strategy**: OTHER
- **Note**: Per-segment state in ConcurrentHashMap; the access log is a CopyOnWriteArrayList bounded by MAX_TRACKED_ACCESSES with a LongAdder drop counter, so an unbounded test cannot exhaust the heap and the report states how many samples were dropped.

### se.deversity.asynctest.diagnostics.SharedMessageDigestDetector
- **Strategy**: OTHER
- **Note**: Per-instance state in ConcurrentHashMap with get-then-computeIfAbsent hot path; thread-id/name sets are ConcurrentHashMap.newKeySet().

### se.deversity.asynctest.diagnostics.SharedSecureRandomDetector
- **Strategy**: OTHER
- **Note**: Per-instance state in ConcurrentHashMap with double-check (get-then-computeIfAbsent) hot path; thread-id/name sets are ConcurrentHashMap.newKeySet().

### se.deversity.asynctest.diagnostics.SharedServiceLoaderDetector
- **Strategy**: OTHER
- **Note**: Per-loader state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector; the lock probe, the round verdict and the thread names are SelfGuard's, and the operations are a concurrent set that only grows.

### se.deversity.asynctest.diagnostics.SharedSplittableRandomDetector
- **Strategy**: OTHER
- **Note**: Per-instance state in ConcurrentHashMap with get-then-computeIfAbsent hot path; thread-id/name sets are ConcurrentHashMap.newKeySet().

### se.deversity.asynctest.diagnostics.SharedSslEngineDetector
- **Strategy**: OTHER
- **Note**: One state per engine in the inherited weak identity map; each direction is a ThreadTrackedInstance, whose verdict moves by compare-and-set.

### se.deversity.asynctest.diagnostics.SharedStatefulCryptoDetector
- **Strategy**: OTHER
- **Note**: Per-instance state in ConcurrentHashMap with double-check (get-then-computeIfAbsent) hot path; thread-id/name sets are ConcurrentHashMap.newKeySet().

### se.deversity.asynctest.diagnostics.ShutdownHookMisuseDetector
- **Strategy**: OTHER
- **Note**: The hooks are a concurrent map keyed by identity, the round a counter that only the runner's thread moves. A registration is recorded before the JVM has it, so a removal on another thread cannot be recorded first and leave a hook behind that is gone.

### se.deversity.asynctest.diagnostics.SpuriousWakeupDetector
- **Strategy**: OTHER
- **Note**: ConcurrentHashMap stores state per monitor instance.

### se.deversity.asynctest.diagnostics.StaticInitDeadlockDetector
- **Strategy**: OTHER
- **Note**: Holder and wait maps are ConcurrentHashMap keyed on class name / thread id. The live-thread sample is taken at most once and cached in an AtomicReference so analyze() stays idempotent even though the threads it observes are not.

### se.deversity.asynctest.diagnostics.ThisEscapeDetector
- **Strategy**: OTHER
- **Note**: Per-instance state in ConcurrentHashMap with get-then-computeIfAbsent hot path; escape descriptions and observer-thread sets are ConcurrentHashMap.newKeySet(); the completed flag is volatile.

### se.deversity.asynctest.diagnostics.ThreadContextClassLoaderLeakDetector
- **Strategy**: OTHER
- **Note**: The tasks a thread is inside of are a linked stack in a ThreadLocal, so each is touched only by its own thread. What was left behind is kept in ConcurrentHashMaps, by name and identity hash: a reference to the class loader would be the very leak this reports.

### se.deversity.asynctest.diagnostics.ThreadLocalCacheDegradationDetector
- **Strategy**: OTHER
- **Note**: One state object per ThreadLocal name in a ConcurrentHashMap; instance identities and thread ids are concurrent key-set views, so counting is idempotent under repeated recording from the same thread - a value read twice adds nothing.

### se.deversity.asynctest.diagnostics.ThreadLocalRandomMisuseDetector
- **Strategy**: OTHER
- **Note**: Per-instance state in ConcurrentHashMap with get-then-computeIfAbsent hot path; misusing-thread sets are ConcurrentHashMap.newKeySet().

### se.deversity.asynctest.diagnostics.TryLockMisuseDetector
- **Strategy**: OTHER
- **Note**: ConcurrentHashMap tracks tryLock attempts, results, and unlock violations.

### se.deversity.asynctest.diagnostics.UnmodifiableViewBackingMutationDetector
- **Strategy**: OTHER
- **Note**: Per-collection state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector. The uses of a round are an immutable list behind an AtomicReference: a use is published by compare-and-set first and compared with the others after, so of two concurrent uses at least one sees the other. Locks are kept as identity hashes, as SelfGuard keeps them, because the collection itself may be one and would keep its own state alive.

### se.deversity.asynctest.diagnostics.UnreachableMaxPoolSizeDetector
- **Strategy**: OTHER
- **Note**: Per-pool state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector, created only for a pool with a finding; its sizes are final and the longest backlog is an atomic raised with accumulateAndGet.

### se.deversity.asynctest.diagnostics.UnstructuredCoroutineLeakDetector
- **Strategy**: OTHER
- **Note**: Per-job state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector; each state's launch site is final and its job a final weak reference, so a state is read without a lock. analyze() reads every job's isActive() when it runs, after the workers quiesced.

### se.deversity.asynctest.diagnostics.VarHandleNonAtomicUpdateDetector
- **Strategy**: OTHER
- **Note**: Per-location state in ConcurrentHashMap keyed on a (handle, receiver) identity record; pending reads are a per-thread ConcurrentHashMap entry; counters are LongAdder and detail lists are CopyOnWriteArrayList bounded by MAX_DETAILS.

### se.deversity.asynctest.diagnostics.VirtualThreadMonitorSerializationDetector
- **Strategy**: OTHER
- **Note**: One state object per monitor identity in a ConcurrentHashMap. Queue depth, and the virtual threads in it, are atomic counters whose peaks are raised with a CAS retry loop, so a peak observed under contention is never lower than the true peak.

### se.deversity.asynctest.diagnostics.VirtualThreadNativeCarrierHoldDetector
- **Strategy**: OTHER
- **Note**: The start of a thread's native call lives in a ThreadLocal, touched only by that thread; the virtual threads inside native calls are a ConcurrentHashMap, counted when a long hold returns, and the peak of that count is raised with a CAS loop; long holds are tallied per call name in a ConcurrentHashMap, each tally under its own monitor; the round number is an AtomicInteger.

### se.deversity.asynctest.diagnostics.VirtualThreadPoolingDetector
- **Strategy**: OTHER
- **Note**: Per-instance state in ConcurrentHashMap with get-then-computeIfAbsent hot path; thread-id map values use AtomicInteger counters and ConcurrentHashMap.newKeySet().

### se.deversity.asynctest.diagnostics.VirtualThreadResourceSaturationDetector
- **Strategy**: OTHER
- **Note**: One state object per resource in a ConcurrentHashMap. The waiters, and the virtual threads among them, are atomic counters whose peaks are maintained with a CAS retry loop, so a peak observed under contention is never lower than the true peak.

### se.deversity.asynctest.diagnostics.WeakHashMapSharedDetector
- **Strategy**: OTHER
- **Note**: ConcurrentHashMap-backed instance tracking; per-instance State holds ConcurrentHashMap.newKeySet() for thread ids/names.

## Security-Critical Code
- **Rule**: This code is security-critical. Do not weaken security properties. Every change must be explicitly reviewed for security impact.

### se.deversity.asynctest.diagnostics.SharedMessageDigestDetector
- **Aspect**: cryptography (hash integrity / MAC / signature state)

### se.deversity.asynctest.diagnostics.SharedSecureRandomDetector
- **Aspect**: cryptography (RNG quality)

### se.deversity.asynctest.diagnostics.SharedStatefulCryptoDetector
- **Aspect**: cryptography (confidentiality / integrity / authenticity state)

## Immutable Type

### se.deversity.asynctest.diagnostics.SiteCapture.Site
- **Rule**: This type is immutable. Never introduce non-final fields, setters, or mutating methods.
- **Note**: Java record — fields are final by language; types are all primitives or String.

## Public API Surface Protection
- **Rule**: Exposes public API. Preserve signature, Javadoc, and behavior without breaking backwards or source compatibility.
- **Applies to**: `se.deversity.asynctest.diagnostics.DetectorDefaultSeverity`, `se.deversity.asynctest.diagnostics.DetectorTrust`, `se.deversity.asynctest.diagnostics.GradedFindings`, `se.deversity.asynctest.diagnostics.SiteCapture.Site`, `se.deversity.asynctest.diagnostics.TrustTier`

## Mirrored — Keep In Sync
- **Rule**: Free to change, but every mirror must change in the same commit.

### se.deversity.asynctest.diagnostics.DetectorDefaultSeverity
- **Mirrors**: se.deversity.asynctest.DetectorType, se.deversity.asynctest.diagnostics.DetectorTrust
- **Reason**: An entry here is the severity a built-in detector's findings carry at the failOn gate when its report marks none. A detector missing from both this table and the marker convention silently falls back to HIGH, which is the defect this table exists to fix.
- **Enforced by**: se.deversity.asynctest.architecture.DetectorSeverityMarkerTest

### se.deversity.asynctest.diagnostics.DetectorFeeds
- **Mirrors**: se.deversity.asynctest.DetectorType, se.deversity.asynctest.diagnostics.DetectorTrust, docs/DETECTOR_CATALOG.md
- **Reason**: Every DetectorType resolves to exactly one feed, the AGENT set must equal the detectors the telemetry bridge and collection hooks are compile-wired into, and the catalog's feed listing must name the same classes this table classifies. A feed that drifts misleads the user deciding whether attaching the agent buys them anything.
- **Enforced by**: se.deversity.asynctest.architecture.DetectorFeedCoverageTest

### se.deversity.asynctest.diagnostics.DetectorTrust
- **Mirrors**: se.deversity.asynctest.DetectorType, se.deversity.asynctest.DetectorRegistry, docs/DETECTOR_CATALOG.md
- **Reason**: Every DetectorType needs exactly one row, and each row names the detector class whose simple name keys the report map (DetectorRegistry.ifIssue). A row naming a class the registry's factory row does not create silently stops resolving, and the finding loses its tier without anything going red.
- **Enforced by**: se.deversity.asynctest.architecture.DetectorTrustCoverageTest
<!-- VIBETAGS-END -->
