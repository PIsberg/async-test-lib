# What each weaver inserts

The agent's weavers rewrite bytecode, so what each inserts, in which mode, is a contract: the
library's hooks read exactly that stack. This page is the reference. It used to live inline in the
`@AICore` note on `AsyncTestAgent`, where it loaded into every agent session; the note now keeps
only the invariants and points here. Each weaver's own javadoc says the same in more detail. A
change to a weaver changes this page in the same commit.

Which modes run which weaver, and what each option turns on, is in
[attaching.md](attaching.md); what the agent does not see is in [limitations.md](limitations.md).

## Installing

The INSTALLED gate must stay at-most-once per JVM: every entry point (premain, agentmain, selfAttach) races on the same compareAndSet, and a second transformer would double-weave accesses and double-count every one. premain installs without retransformation because classes are woven as they load, and decorates rather than rebases them (TypeStrategy DECORATE: a rebase describes every method generically first, and a kotlinc value class's static -impl method naming the class's type variable failed that, #1467); both modes compile only the declared-method graph (MethodGraph.Compiler.ForDeclaredMethods), since no weaver overrides or implements a method and the full graph resolves every supertype's generic signature, which a shaded library's mismatched one failed (#1985); both modes raise ASM's limits on recomputing a method's frames to 1 GiB and 10 billion operations per method (FrameComputeLimits, on Byte Buddy's class writer and on the two weavers' buffers), since a method weaving grows past 32 KB is rewritten with wide jumps and its frames recomputed, and the 10 MB and 100 million defaults left Neo4j's LogicalPlan2PlanDescription unwoven with "Too many operations" (#1992); agentmain must keep RETRANSFORMATION + disableClassFormatChanges(), which is only safe while no weaver adds a member, and there are four besides the Advice, which is a method-entry prologue.

## FieldAccessWeaver

FieldAccessWeaver inserts a stack-neutral, branch-free call before each field instruction, a load of the monitor plus a call at the entry of a synchronized method and before each of its returns (#822), a DUP of the monitor, an ALOAD of the local the owner was loaded from, an LDC of the field and a call before a MONITORENTER whose monitor the four instructions before it read from an instance field (ALOAD, GETFIELD, DUP, ASTORE, with no label between, #793), a DUP plus call after a VarHandle reference getAndSet it does not substitute (the ownership take, #555), DUP2 and SWAP plus a call before a JCTools offer, and a DUP before plus DUP_X1 and SWAP plus a call after a JCTools poll (#664), the same before a commons-pool2 GenericObjectPool returnObject and after its borrowObject, matched by the owner's name tail (#1983), with the copy of the pool put under a timed borrow's wait by SWAP, DUP_X1 and SWAP for a Duration and DUP2_X1, POP2, DUP, DUP2_X2 and POP2 for a long (#2058), a copy of owner and value plus a call before a volatile field store and after a volatile field load, with a DUP of the receiver before an instance load (#742), and the same after every plain reference field load (the guarded hand-off, #1247; in every method, since a helper may run under its caller's monitor, #1754), a DUP_X2, POP, DUP2_X1, POP, SWAP and a call returning the value before a reference AASTORE, and a SWAP, DUP_X1, SWAP before plus a DUP_X1 and a call after a reference AALOAD, in a synchronized method, after a MONITORENTER in its method, after a call named lock, lockInterruptibly or tryLock in its method, or in a class that declares or inherits a java.util.concurrent.locks field (#1723) (the guarded hand-off through an array element, #1596), and replaces an int VarHandle, AtomicIntegerFieldUpdater, AtomicBoolean or AtomicInteger store, swap or value-returning release, or a reference-slot store or getAndSet on an AtomicReference, its updater, its array or an instance-field VarHandle, or an acquiring reference read, an AtomicReference get or getAcquire, an updater get, an AtomicReferenceArray get or getAcquire or a VarHandle getVolatile or getAcquire (the acquire of the store it returned, #741), or an AtomicStampedReference get, getReference, set, compareAndSet, weakCompareAndSet or attemptStamp (#817), or an AtomicInteger get or an AtomicLong get, store or compare-and-set (a get then set, #1157), or an AtomicLong getAndSet, compareAndExchange or its acquire or release flavour, acquire or release weak swap, or update or accumulate form (#1317), or an AtomicIntegerFieldUpdater get, incrementAndGet or getAndIncrement (the check and act halves of a check-then-act on the field, #1275), or an AtomicLongFieldUpdater get, store, compareAndSet, getAndSet, arithmetic, update or accumulate form (#1275, #1317), or an int instance-field VarHandle getVolatile or getAcquire (#1275, #1317), or any of those VarHandle forms on a long instance field (#1275, #1317), or an AtomicIntegerArray or AtomicLongArray element read, store, swap, exchange, arithmetic, update or accumulate form (#1317), or an AtomicBoolean get (the acquire of the store it returned, #1315), or a getAcquire on any of the three, or an AtomicInteger or AtomicLong intValue or longValue (the same acquire, #1317), or an AtomicInteger or AtomicLong increment, decrement or add (a get then an update, #1249), or an AtomicReference updateAndGet, getAndUpdate, accumulateAndGet, getAndAccumulate, compareAndExchange or weakCompareAndSetVolatile (a get then a compareAndSet, #1334), or the same forms on an AtomicReferenceArray element, or an AtomicReferenceFieldUpdater updateAndGet, getAndUpdate, accumulateAndGet or getAndAccumulate, or a reference VarHandle compareAndExchange or weakCompareAndSet (#1336), with a static hook consuming the same stack and returning the same result, plus one POP, or one POP2 for a long result, where a VarHandle call site declared a void result (#1494), and one CHECKCAST to the declared type after a VarHandle reference getAndSet, compareAndExchange or acquiring read (the spinlock, #554, #558, #658, #667; the ownership offer and take, #664).

## CollectionAccessWeaver

CollectionAccessWeaver replaces each call its tables list with a static hook consuming the same stack, and inserts only the monitor loads and the loop back-edge call its own rules describe.

## ThreadConstructionWeaver

ThreadConstructionWeaver inserts a DUP plus a call after the constructor call of a new Thread(...), and an ALOAD 0 plus a call after a Thread subclass constructor's superclass call (#737), and before the constructor call of a new Thread(Runnable) or new Thread(ThreadGroup, Runnable) a DUP, of a new Thread(Runnable, String) or new Thread(ThreadGroup, Runnable, String) a DUP2 and POP, or of a new Thread(ThreadGroup, Runnable, String, long) a DUP2_X2, POP2, DUP2_X2 and POP, plus a call handing over the target, and for a new Thread(ThreadGroup, Runnable, String, long, boolean) a call taking the boolean aside first and a call pushing it back after (#1442), and the same before a direct Thread subclass's superclass call to one of those constructors, when the library has that hook (#1350, #1401).

## ConstructionWeaver

ConstructionWeaver inserts a call that consumes and returns the order argument before a LinkedHashMap(int, float, boolean) constructor call and a DUP or an ALOAD 0 plus a call after it (#807), a DUP plus a call after a new CompletableFuture() constructor call (#1054), with an LDC of the method's name before the call in a method declared to return a CompletableFuture, CompletionStage or Future, and in such a method a DUP, the same LDC and a call before each ARETURN (#1741), and an ALOAD 0, an LDC of the class name and a call before each RETURN of a constructor and after a this(...) delegation (#791); it leaves alone a class in a named module that cannot read the library.

## InterruptHandlerWeaver

InterruptHandlerWeaver inserts an LDC of the locations of a method's InterruptedException handlers that neither rethrow nor restore the flag, and a call, before the first instruction of a method that declares one. For handlers that restore the flag and then go round their loop back into the range they protect, with no throw, return or read of the flag on the way (#2009), it inserts an LDC of their locations and a call of `interruptRetryingMethodEntered` there too, and, right after each `Thread.currentThread().interrupt()` on such a path, an LDC of the same locations, an LDC of the handler's location and a call of `interruptRetryingFlagRestored`. Only that call counts as the restore there, and a local set on the way decides the branch that reads it, so `done = true` under `while (!done)` ends the walk. To follow where a thread's interrupt flag came from (#1964), it inserts a DUP, an LDC of the catch's location or an ACONST_NULL, and a call of `interruptCaught` before the first instruction of each catch of InterruptedException, Exception or Throwable, the location when the catch is an InterruptedException handler that leaves the loop around every range it protects (a backward jump spans the whole range, and every path from it returns or throws without coming back into the range or reading the flag); an LDC of the location and a call of `interruptSetOnThisThread` right before each `Thread.currentThread().interrupt()`, so the hook can see whether the flag was already set; a DUP of the receiver, an LDC of the location and a call of `interruptSetOnThread` right before every other `Thread.interrupt()` owned by `Thread` or by a subclass of it, which javac names as the owner of an `interrupt()`, `interrupted()` or `currentThread()` written inside or called on the subclass (#2118; resolved once per owner through the type pool), which hands a receiver that is the calling thread, a `self.interrupt()` through a stored reference, to the same bookkeeping (#2098), including a `currentThread()` that meets another receiver at a join (a stack map frame between it and the call); a DUP and a call of `interruptFlagCleared` right after each `Thread.interrupted()`, in every method of a woven class, not only those with a handler; and a call of `interruptCallProtected`, which takes and leaves nothing, right before each call (other than a constructor call or a `Thread.interrupt()`) inside a range that such a loop-leaving catch protects (#2117), so a flag this thread set and that unwoven code cleared since is no longer taken for the origin of the next interrupt. The catch insertion takes the stack from one value to three; `QueuePollAnalysis` and `AtomicStoreTaintAnalysis`, which read the method before the class writer recomputes `max_stack`, compute their own. It leaves alone a class in a named module that cannot read the library.

## PersistenceHandleWeaver

PersistenceHandleWeaver inserts, before a call whose owner is a JPA EntityManager or Hibernate Session by name, a stack-neutral copy of the receiver (DUP; SWAP, DUP_X1; or DUP2_X1, POP2, DUP_X2 for zero, one or two one-slot arguments) and a call, and leaves calls with more or wider arguments alone (#992).

## LockOwnerCloseWeaver

LockOwnerCloseWeaver inserts, before an INVOKEVIRTUAL or INVOKEINTERFACE of `close()V` whose owner at the call site is not in `java/`, `javax/`, `jdk/`, `sun/` or `com/sun/`, or is AutoCloseable or Closeable, a DUP of the receiver and a call of `lockOwnerClosing(Object)` (#1986); an INVOKESPECIAL (`super.close()`) is left alone. `LockLeakDetector` then ends the closing thread's holds of each lock whose class is declared in the closed object's class or a superclass and is neither a `java.` class nor a ReentrantLock, and `HeldLocks` and `LockOrderValidator` end the same holds, plus that of a lock or `ReadWriteLock` closing itself, a ReentrantReadWriteLock exempt (#2097). It runs with collection weaving and is the innermost wrapper, visited before the field weaving and every table: a wrapper visited later sees what an earlier one inserted, and the poll and store analyses would read the receiver handed to the hook as tested (#1278).

## RunBlockingWeaver

RunBlockingWeaver inserts, before a static call of kotlinx.coroutines.BuildersKt.runBlockingK, runBlocking or their $default bridges by name, one call of a ()V hook that takes and leaves nothing, in every woven class outside kotlinx.coroutines (#1007).

## PoolHandOffWeaver (default mode)

PoolHandOffWeaver, in the default mode only, where FieldAccessWeaver does not run, inserts the same DUP2, SWAP and call before a commons-pool2 GenericObjectPool returnObject and the same copy of the pool before plus DUP_X1, SWAP and call after its borrowObject, untimed or timed (#2058), and nothing else (#2057).

## MonitorFieldWeaver (default mode)

MonitorFieldWeaver, in the default mode only, inserts the same DUP, ALOAD, LDC and call FieldAccessWeaver inserts before a MONITORENTER whose monitor the four instructions before it read from an instance field, in every method but a constructor, and nothing else (#1976).

## KotlinMutexWeaver

KotlinMutexWeaver replaces a kotlinx.coroutines.sync.Mutex lock, unlock or tryLock call, or its static $default bridge, or a kotlinx.coroutines.selects.SelectBuilder invoke of a SelectClause2 (an inlined select clause, #1220), matched by owner, name and descriptor, with a static hook consuming the same stack and returning the same result, in every woven class outside kotlinx.coroutines (#1007); before a tryLock or SelectBuilder hook it first loads the enclosing coroutine's continuation, an ALOAD 0 in an instance invokeSuspend(Object), an ALOAD of a trailing Continuation parameter no non-reference store has overwritten, or an ACONST_NULL, which the hook takes as its last argument (#1220).

## CoroutineStepWeaver

CoroutineStepWeaver, with fields=true and whatever includes= says, replaces the INVOKEVIRTUAL invokeSuspend(Object) in kotlin stdlib's BaseContinuationImpl.resumeWith, with a static hook taking the same stack and returning the same result, which marks the coroutine step and makes the call through a handle (#1007); where that module is named (kotlin.stdlib on a module path) the class is woven only once the agent has given it a read edge to the hook's module and opened kotlin.coroutines.jvm.internal to that module alone, and left unwoven when it cannot, since the hook opens the protected invokeSuspend and would otherwise fail every coroutine (UpdaterAccess.openCoroutineSteps, #1468).

## PoolTaskWeaver

PoolTaskWeaver inserts, at the entry of a beforeExecute(Thread, Runnable) or afterExecute(Runnable, Throwable) in a ThreadPoolExecutor subclass, and of a rejectedExecution(Runnable, ThreadPoolExecutor) in a RejectedExecutionHandler, an ALOAD of the task parameter, a call returning a Runnable and an ASTORE back into it, and reports the class to the library by reflection, silently (#1173).

## TimerTaskWeaver

TimerTaskWeaver inserts an ALOAD 0 and a call at the entry of the run() of a java.util.TimerTask subclass, and the same before each of its RETURNs, so the timer thread running a task a woven Timer.schedule recorded is attributed to that run (#1351).

## ArrayAccessWeaver

ArrayAccessWeaver, with arrays=true, inserts before each array element load a DUP2, an element-kind constant and a call, and before each store a DUP_X2, POP, DUP2_X1 (or DUP2_X2, POP2, DUP2_X2 for a long or double value), the constant and a call, leaving array, index and value as they were (#1250).

## Static initializers (FieldAccessWeaver)

FieldAccessWeaver, with fields=true, also inserts a call of the ()V hook ClassInitHooks.entered at the start of a woven <clinit> and of ClassInitHooks.exited before each of its RETURNs, and nothing else there; ClassInitHooks touches only the JDK, so it cannot start a circular class initialization, and the library drops field accesses made while a thread is inside (#1616).

## Frames

So frames stay valid and only maxStack grows (COMPUTE_MAXS, never COMPUTE_FRAMES, which would load classes from inside the agent).

## Module openings and read edges

In every mode, install and the transformer open java.util.concurrent.locks, with fields=true also java.util.concurrent.atomic, and with collections=true also java.util, java.io and java.util.concurrent (a synchronized wrapper's mutex, #996; a piped writer's sink, #994; a CyclicBarrier's lock and generation, #1246), to one module per woven loader and to nothing else: the module of the TelemetryRegistry copy that loader resolves, never the woven loader or its ancestors as such (UpdaterAccess, #659, #668, #855); the locks opening lets the library read a ReentrantLock owner at analysis. In every mode, a woven class in a named module gets a read edge to the library copy its loader resolves (UpdaterAccess.letRead, #862): the JVM's own edge for a transformed class reaches only the agent loader's unnamed module. The library resolves an updater bound before the attach by reading the JDK implementation from that copy (JdkUpdaterShapeCanaryTest pins the shape it reads), and the opening must fail silently like the rest of install.

## Loaders that cannot see the library

In every mode, a class whose loader cannot find TelemetryRegistry, or with collections=true AgentConstructionHooks, is left unwoven, each loader asked once (libraryVisibleFrom, #1833): woven, it failed with NoClassDefFoundError the first time it ran, even with no options.

## Failure and initialization

Nothing may throw out of premain: an exception there aborts JVM startup, which is why install() catches Throwable and releases the gate rather than propagating. Both modes use AgentBuilder.InitializationStrategy.NoOp: no weaver needs a loaded-type initializer, and Byte Buddy's default self-injection gave every class woven at load a <clinit> that loads net.bytebuddy.dynamic.Nexus through the system class loader, whose lock virtual threads initializing classes at once contend on and pin (#984). The Premain-Class / Agent-Class manifest entries live in this module's jar, which is why attaching uses -javaagent:async-test-agent.jar.

Both modes read a class through StrayCodeLabels (#2024), which drops a local variable type annotation whose range starts or ends at a label the code never placed. javac can put such a range inside an instruction (Calcite 1.42.0's SqlFunctions.<clinit>, ranges 8 to 63 and 54 to 63, each end inside a putstatic); ASM writes the never-placed label as offset 0, so the weavers that buffer a class and read it back (FieldAccessWeaver for its store verdicts, #1191; a CollectionAccessWeaver table for its poll verdicts and spared initializer helpers, #1278, #1616) failed with "Index 65536 out of bounds" and left the class unwoven, and every other mode handed on a class no later ASM reader could read. No reflection API returns these annotations. A class an earlier ASM-based agent has already written that way fails in Byte Buddy's own first read, before any visitor (#2120).
