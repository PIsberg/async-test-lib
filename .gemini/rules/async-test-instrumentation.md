<!-- VIBETAGS-START -->
# Rules for async-test-instrumentation

<!-- VIBETAGS-MODULE: async-test-agent -->
## Core Functionality

### se.deversity.asynctest.agent.AsyncTestAgent
- **Sensitivity**: Critical
- **Note**: The INSTALLED gate must stay at-most-once per JVM: every entry point (premain, agentmain, selfAttach) races on one compareAndSet, and a second transformer would double-weave and double-count every access. Nothing may throw out of premain, since an exception there aborts JVM startup: install() catches Throwable and releases the gate. Both modes decorate the class file rather than rebase or redefine it (#1467, #715) and compile only the declared-method graph (#1985), and agentmain keeps RETRANSFORMATION + disableClassFormatChanges(), which is safe only while no weaver adds a member. Every weaver is stack-neutral and branch-free, so frames stay valid and only maxStack grows: COMPUTE_MAXS, never COMPUTE_FRAMES, which would load classes from inside the agent. ComputeWeaver alone adds an exception handler, and writes that handler's frame itself. SynchronizedMethodBlocks is no weaver but a transformer ahead of them: it clears a method's synchronized flag, which the JVM allows only as a class first loads, so it must clear it again on every retransformation of that class and never on one loaded before (#2113). Both modes use InitializationStrategy.NoOp, because Byte Buddy's self-injection made virtual threads pin on the Nexus lock (#984). A class whose loader cannot see the library is left unwoven (#1833), and module openings go only to the module of the library copy a loader resolves and fail silently (#659, #668, #855). The exact sequence each weaver inserts, the mode it runs in, and the module openings are in docs/agent/weaving.md; change that page with the weaver.

## Contract-Frozen Signature
- **Constraint**: You may change internal logic, but MUST NOT modify the method name, parameters, return type, or checked exceptions.

### se.deversity.asynctest.agent.AgentOptions
- **Reason**: The class is package-private but the agentArgs grammar it parses is public surface: users type it on the -javaagent: command line. Key names (includes/excludes/debug), the comma-or-semicolon separator, the bare-token continuation that lets one key carry several values, and case-insensitive key matching are all part of that contract — changing any of them breaks existing launch scripts silently. Parsing must stay total: it is called from premain, where a thrown exception aborts JVM startup, so unknown keys are ignored and malformed input degrades to the default instrument-everything behaviour rather than failing.

### se.deversity.asynctest.agent.AtomicFieldRegistry
- **Reason**: Resolved reflectively so async-test-agent keeps its zero-dependency boundary on async-test-lib, which ArchitectureTest enforces in both directions. The method name and signature must match TelemetryRegistry.atomicallyManaged(String). Every failure path here must stay silent: this only ever suppresses findings, so losing it degrades precision rather than correctness, while throwing out of a class transformation would fail the user's test run.

### se.deversity.asynctest.agent.CollectionAccessWeaver
- **Reason**: The hook class name and the method names here are the other half of AgentCollectionHooks and AgentLockHooks: they are matched by erased signature at weave time, so renaming a hook or changing a parameter type breaks weaving with a NoSuchMethodError inside user code rather than at compile time. What a substitution may do to the stack is the contract of SubstitutingMethodVisitor. Collection weaving is opt-in (collections=true) because it instruments every listed call in every matched class.

### se.deversity.asynctest.agent.SubstitutingMethodVisitor
- **Reason**: Each substitution must consume exactly the stack its original invocation consumed - stack-shape-neutral and member-free is what keeps retransformation safe under disableClassFormatChanges(). The visitor changes exactly one kind of invokedynamic: a LambdaMetafactory metafactory or non-serializable altMetafactory whose implementation handle matches a table entry is pointed at that entry's hook, so a method reference such as builder::append is observed (#550). Every other bootstrap, ObjectMethods for records above all, must pass through as the same argument array, read only through ASM's Handle: parsing bootstrap constants is what made every Java record fail to instrument when this went through MemberSubstitution, and a rewritten serializable lambda would fail to deserialize. The one-instruction lookahead behind whenResultDiscarded and whenResultTested is a flag meaning the instruction just emitted was a substituted call whose result may be discarded or tested: visitInsn(POP) for a discard hook and visitJumpInsn(IFNE) for a tested hook, which takes the boolean and returns it in front of the jump (#1501), are its only consumers and every other visit method must clear it, because a stale flag would turn an unrelated POP into a call whose parameter does not match the value on the stack, which is a VerifyError in the user's class at load time. SubstitutingVisitorClearsLookaheadEverywhereTest enumerates MethodVisitor to keep that override list complete. Inside a synchronized method, an entry with a synchronized variant (the sleeps, and the queue offers and takes, #796) first loads the method's monitor, ALOAD 0 or an LDC of the class for a static method, which the variant consumes as its last parameter: one more value and no branch, so only maxStack grows, and the substitution wrapper asks for COMPUTE_MAXS itself. A queue offer or take in any other instance method loads this the same way for its hook to probe (#751), except in a constructor, where this may be uninitialised and would not verify, after a store to local 0, and where the stack map frame in force has dropped this from local 0, as a shrinker may (#2055); a synchronized method in that state gets the plain hook. Besides the tested-result call, the instructions the visitor inserts outside a substitution are the loop back-edge call in front of a jump that comes back over a woven Object.wait (#694), and the wait-returned call right after a wait such a loop encloses, which a dry replay of the buffered method finds before the emitting one and which must hand nothing over (#1555): both must stay static ()V calls, because the jump's operands are already on the stack beneath it and anything that took or left a value, or added a branch, would need the frames COMPUTE_MAXS does not recompute.
<!-- VIBETAGS-MODULE-END: async-test-agent -->
<!-- VIBETAGS-MODULE: async-test-analysis -->
## Core Functionality

### se.deversity.asynctest.analysis.StaticPinningScanner
- **Sensitivity**: High
- **Note**: The whole module is this one class plus ASM, and ArchitectureTest pins both directions: nothing here may reference the library, and asm may not leak out of here. Keep the analysis one-directional — if the scanner starts needing the runner or a detector, that is a design question, not a dependency to add. The asymmetry in the findings is deliberate and must be preserved: monitor depth is tracked within a single method body only, so cross-method synchronization yields false negatives, and MONITOREXIT on exception-handler edges may undercount depth. False negatives are acceptable here; a false positive is not, because the scanner runs without executing tests and has no way to confirm a site.
<!-- VIBETAGS-MODULE-END: async-test-analysis -->
<!-- VIBETAGS-MODULE: async-test-lib -->
## Core Functionality

### se.deversity.asynctest.telemetry.ControlledSchedule
- **Sensitivity**: High
- **Note**: A seed replays a round only while every decision of who runs next depends on state changed at scheduling points: statuses, priorities, the step count, and the lock holds and pending acquisitions grant() consults (#1022). grant() reads no clock and no thread state; only watch() may, and the look at what escaped workers still hold (#2220), whose round no longer replays anyway; each decision watch() makes is counted as an escape, which tells the runner the seed no longer replays, except the two whose outcome the holds and statuses alone decide (an ended child; a worker blocked entering a monitor a paused peer holds, #2112). grant() must keep handing the round out when every ready worker waits on a held lock, counted as a fallback, or correct wait/notify code stalls (ControlledScheduleLockTest). A grant() that read time or thread state, or an escape left uncounted, still passes every run and makes the printed replay line a false promise. The full rules (stale holds, adopted threads and tasks, rendezvous, interrupts, closed rounds; #1021 to #1495) are in docs/architecture/controlled-schedule.md.

## Performance Constraints

### se.deversity.asynctest.benchmark.BenchmarkRecorder
- **Rule**: Optimal complexity required. O(n^2) is forbidden on hot paths.
- **Constraint**: recordInvocationStart() and recordInvocationEnd() are called on the hot path inside every invocation round. Keep them allocation-free and avoid acquiring locks in the common case.

## Observability Instrumentation

### se.deversity.asynctest.benchmark.BenchmarkRecorder
- **Rule**: Do not remove or rename instrumentation without flagging the affected dashboard.
- **Details**: Metrics: benchmark.invocation.times. Logs: [BENCHMARK] Baseline created, [BENCHMARK] Baseline updated, [BENCHMARK] STABLE, [BENCHMARK] REGRESSION, [BENCHMARK] IMPROVEMENT. Note: Hot path telemetry used by JUnit benchmark metrics and baseline regression checks.

## Feature Flag Gate

### se.deversity.asynctest.benchmark.BenchmarkRecorder
- **Flag**: 'async-test.benchmarking.enabled' (default: false)
- **Rule**: This code is gated behind a feature flag. Preserve the flag check. Never assume the flag is always active.

## Memory Budget Constraints
- **Policy**: NO_AUTOBOXING
- **Rule**: Strictly limit or prevent object allocations.
- **Applies to**: `se.deversity.asynctest.benchmark.BenchmarkRecorder.recordInvocationEnd(long)`, `se.deversity.asynctest.benchmark.BenchmarkRecorder.recordInvocationStart()`

## Contract-Frozen Signature

### se.deversity.asynctest.telemetry.ClassInitHooks
- **Constraint**: You may change internal logic, but MUST NOT modify the method name, parameters, return type, or checked exceptions.
- **Reason**: Called from bytecode the agent rewrites: FieldAccessWeaver inserts calls of entered() and exited(), both ()V, at the start of a woven <clinit> and before each of its returns, matched by name at weave time, and AsyncTestAgent requires this class by name before it weaves a class loader's classes. Runs inside other classes' static initializers, so it must touch nothing but the JDK, must not throw, and must cost one volatile read on every field access while no thread is in one.

## Strict Classpath Integrity

### se.deversity.asynctest.benchmark.BenchmarkComparator.readStore(java.io.File)
- **Rule**: Prohibit dynamic class loading, custom classloaders, runtime reflection hacks, or execution of dynamic external code.
- **Reason**: Java native deserialization sink. The BASELINE_FILTER allow-list (ending in !*) must resolve every class in the stream and reject all others, preventing arbitrary class loading (CWE-502 RCE). Never widen the filter or remove setObjectInputFilter.

## Mirrored — Keep In Sync

### se.deversity.asynctest.telemetry.TelemetryBridge
- **Rule**: Free to change, but every mirror must change in the same commit.
- **Mirrors**: se.deversity.asynctest.diagnostics.DetectorFeeds, docs/DETECTOR_CATALOG.md
- **Reason**: DetectorFeeds.fedBy(AGENT) must equal the detectors the woven streams actually reach, and this class is one of those streams. The gate reflects over this class's declared constructors and methods and asserts the detector types it is compile-wired to are exactly {AtomicityValidator}. Routing a second detector here without adding its AGENT row leaves the catalog telling users the agent buys them nothing for that detector.
- **Enforced by**: se.deversity.asynctest.architecture.DetectorFeedCoverageTest
<!-- VIBETAGS-MODULE-END: async-test-lib -->
<!-- VIBETAGS-END -->
