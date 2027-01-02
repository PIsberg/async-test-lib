# Agent limitations

Part of the [Agent Instrumentation Guide](../AGENT.md).

## 7. Limitations (honest)

- **Method granularity only.** The agent records that a getter/setter ran and on which thread.
  It has **no field value** — so any analysis that needs values (e.g. `VisibilityMonitor`'s
  value-divergence check) cannot be driven by field-access telemetry. This is why `TelemetryBridge` routes
  field-access events to `AtomicityValidator` only, whereas the weavers for collections, locks, monitors,
  constructors, and shared instances feed the other agent-backed detectors directly (see
  [What feeds each detector](../DETECTOR_CATALOG.md#what-feeds-each-detector)).

- **Only getters/setters are intercepted, unless `fields=true`.** By default matching is
  `ElementMatchers.isGetter()` / `isSetter()`, so a **direct field access** — `this.x = 1` or
  `return x` inside the class, bypassing an accessor — is not intercepted. Supplying
  [`fields=true`](attaching.md#32-launch-flag-with-arguments) removes that limitation by weaving the field
  instructions themselves, at the cost of instrumenting every field access in every matched class.
  Both halves are pinned against the real weaver, on the same fixture, so the boundary is
  specified rather than assumed: `AgentFeedsDetectorEndToEndTest` attaches without the flag and
  requires the directly-mutated field to produce nothing (with a control in the same run proving
  the pipeline was live while that held), and `FieldWeavingEndToEndTest` attaches with it and
  requires the opposite.
  In practice this means a lost update through a plain field is not reported at default settings:
  a read, copy and write-back of a stored list (LangChain4j 1.24.1 `MessageWindowChatMemory.add`,
  #1974), a `statementCount++` (Calcite's `AvaticaConnection`), or two threads writing one
  buffered stream's `count` (Jedis 8.1.0 `RedisOutputStream`, #1982). All three ran clean with the
  default agent and were reported by `AtomicityValidator` at PROMPT with
  `fields=true;collections=true` (async-findings reports 109, 129 and 144). A run that
  finds nothing with the default agent says so on stderr, once per JVM, and names the two options
  it ran without (#2045).
  A cheaper check of the stream case for the default agent, two threads inside one stream's `write` with no
  common lock, was measured and dropped (#1982): at the method's entry a lock taken inside `write` is not
  held yet, and without the two options `java.util.concurrent` locks are not seen at all, so it would
  report correct streams.
- **Without `fields=true`, `arrays=true` or `collections=true`, the agent does not see `java.util.concurrent`
  locks.** The lock calls (`ReentrantLock.lock()` and the like) are woven with any of them; before
  1.17.0 only with `collections=true` (#1869). With none, a field written through a setter
  only while such a lock is held still looks unguarded, so `AtomicityValidator` can report it as
  "written by N threads with no lock". Since #1866 such a finding ends with a note that says the agent
  did not see these locks. `synchronized` methods, and a `synchronized` block on the object that owns
  the field, are seen in every mode. Attach with either option to have lock calls checked.
- **The agent changes timing, and can hide a race your test's own checks would catch.** Every woven
  field access runs a little extra code. That shifts when threads reach the risky lines, so a race
  that a test's own assertions catch without the agent can stop showing up with it. No detector
  reports such a race, because the bug is in what the library does, not in how it uses threads.
  Measured on Eclipse RDF4J 6.1.0 (#1842) with 8 threads. Each number is one run:

  | Agent setup | `MemoryStore` names with two owners (of 100) | `NativeStore` reads that saw two values (of 14,000) |
  |---|---|---|
  | off | 52, 53, 57 | 20, 24, 30 |
  | `includes=` your own code only | 46, 52 | 12, 15 |
  | `fields=true` off, library woven | 30, 32 | 3, 7 |
  | `fields=true` on the library (default for this probe) | 2, 3 | 0, 0 |

  Measured again on 1.17.0-SNAPSHOT (#1863), `MemoryStore` only, three to ten runs each:

  | Setup | Names with two owners, 100 rounds | 600 rounds |
  |---|---|---|
  | agent off | 42 to 61 | 324 to 349 |
  | agent off, JVM in interpreter mode (`-Xint`) | 4 to 8 | |
  | library woven with neither option | 45 to 56 | |
  | `collections=true` | 24 to 35 | |
  | `fields=true;collections=true` | 1 to 4 | 1 to 2 |
  | both, and `perturb = true` | 0 to 5 | |
  | both, with a field hook that returns at once | 2 to 4 | 11 to 22 |

  `collections=true` alone costs about half of the catches, and `fields=true` most of the rest. Even an
  empty field hook leaves this race about 19 times rarer than with the agent off, so a cheaper one would
  help and not restore it. The likely cause is that woven code is slower: an interpreter with no agent
  hides the race too. More rounds do not restore the rate, but each run of 600 still caught it.

  So when a test checks results (a count, an owner, a value), set
  `@AsyncTest(uninstrumentedRounds = 100)` (1.17.0+, #2334). Those rounds follow the watched ones with the agent's code
  taken out of the classes, and caught the `MemoryStore` race in 38 to 57 of 100 names where the watched rounds before
  them caught 0 to 3
  ([when the agent hides the race](../usage/results-and-practices.md#when-the-agent-hides-the-race)). Before 1.17.0, or
  where the option cannot work, run the test once **without the agent**, or keep `includes=` to your own packages. Take
  the `-javaagent:` off the test JVM, or pass `-Dasynctest.agent=off` where the runner attached it. A run whose body
  fails prints this advice ([results and practices](../usage/results-and-practices.md#is-it-a-race)). A race the agent
  hid fails nothing; the first clean run with `fields=true` names the option instead.
- **JDK and framework classes are never instrumented.** Anything under `java.`/`jdk.`/`sun.`/
  `com.sun.`, Byte Buddy, this library, synthetic types other than Kotlin multifile facade parts
  (#1107), and bootstrap-loaded types are excluded by design.
- **An `addAll` or `putAll` of your own reads a lazy source twice.** The hooks read the source before
  the call, to record what goes in and to publish it, so the source is copied once and the copy is
  what goes in (#2225). A receiver whose `addAll` or `putAll` is its own is handed the caller's
  source instead, since it may ask what that source is, and a source that builds its elements as it
  is read (a Guava `transform` view) then builds them once for the hook and once for the call (#2226,
  accepted). A wrapper that recorded each element as the receiver read it would change the class the
  receiver sees, and not reading the source at all would drop the publication, so a consumer of those
  elements would be reported racing with their producer. The double read happens only when the
  receiver is a `Queue`, publishes its elements, or a detector that reads values is on, and when the source publishes
  them or the thread holds a lock (#1752).
- **A serializable method reference is not woven.** A method reference such as `builder::append`
or `lock::lock` compiles to an `invokedynamic`, and the JVM makes the call from a hidden class
  no agent can weave. The weaver points the lambda factory at the hook instead, so those calls are
  observed like any other (#550), a reference to an atomic such as `flag::get` included, but it leaves a *serializable* lambda (`(Consumer<String> &`
  `Serializable) builder::append`) alone: its generated `$deserializeLambda$` checks the
  implementation method it was compiled against, and a rewritten one would fail to deserialize.
  `MethodReferenceWeavingSparesConfinedUseTest` round-trips one to prove it still works.
- **Drain is best-effort at JVM exit.** The drain thread flushes every 1 ms and once more on
  `stop()`, but events published in the final moments before an abrupt JVM exit may not be
  drained. (Under sustained overload the producer spin-waits rather than dropping events — the
  16 384-slot buffer is not an overwrite buffer — but shutdown timing is still best-effort.)
- **Thread attribution is by the accessing thread.** The event carries the id of the thread
  that ran the accessor. The bridge preserves this by using the explicit-thread-id overload,
  so analysis reflects the worker thread and not the drain thread — but only events from the
  configured worker-thread-id set, and from the threads those workers hand work to, are
  forwarded: a thread a worker starts through a woven `Thread.start`, `Thread.Builder` start or
  `Thread.startVirtualThread` (#834), and a pool thread while it runs a task a worker submitted
  to a JDK executor (#745), registered as a dependent `CompletableFuture` stage, or executed on a
  `ThreadPoolExecutor` (#1155), `ForkJoinPool`, `ScheduledThreadPoolExecutor` (a class of your own that
  extends it included, #2294) or virtual-thread-per-task executor (#741), or an `Executors.unconfigurable*` wrapper around one that a woven call made (#1107),
  or a `java.util.Timer` thread while it runs a `TimerTask` a woven `schedule` or
  `scheduleAtFixedRate` recorded, when the task's class is woven (its `run()` is bracketed; #1351),
  or a wrapper an `Executors` factory built around one, such as `newSingleThreadExecutor`'s (#1269),
  or a task a worker handed to one of these with `invokeAll`, `invokeAny` or a one-shot `schedule`, through an
  `ExecutorCompletionService`, or to `CompletableFuture.completeAsync` (#2290),
  or helping a parallel stream the run started: the `map`, `filter`, `peek` and `mapToObj` lambdas of a
  `Stream`, `IntStream`, `LongStream` or `DoubleStream`, its `flatMap`, `mapMulti`, `takeWhile`,
  `dropWhile` and `sorted` comparator, and the lambdas of its woven terminal operations (`forEach`,
  `forEachOrdered`, `collect` and a `Collector`'s own supplier, accumulator and combiner, `reduce`,
  `min`, `max`, the matches; #1156, #1172). The actions of one `forEachOrdered` are ordered each
  after the one before it, as the JDK promises, so a list or a field only they touch is not read
  as raced; no other lambda of a pipeline is ordered against its siblings. A pipeline stays followed across every `mapTo*`,
  `mapMultiTo*`, `mapToObj`, `boxed`, `as*Stream`, `sorted`, `distinct`, `limit`, `skip`,
  `parallel()`, `sequential()`, `unordered()` and `onClose`. A pipeline ended by `iterator()` lends its
  lambdas the run inside each `hasNext` and `next`, and orders the caller after them when the call
  returns. One ended by `spliterator()` does the same inside each `tryAdvance`, `forEachRemaining` and
  `trySplit` of the spliterator and of every split it hands out, ordering the action after the
  helpers before each element reaches it (#1240); while splits are traversed on several threads at
  once, the lambdas of the calls that overlap run unattributed, a miss rather than a false finding.
  A lambda reaches the workers only through a chain of woven calls: one in unwoven code, a library
  consuming the stream, runs unattributed. Two parallel bulk operations
  outside the Stream API carry the run the same way: the action, and the transformer where there is
  one, of a `ConcurrentHashMap.forEach`, `forEachKey`, `forEachValue` or `forEachEntry` given a
  parallelism threshold, and the generator of an `Arrays.parallelSetAll`, each ordered after the
  call and the caller after them. The map's `search` and `reduce` families, and
  `Arrays.parallelPrefix` and `parallelSort`, are not woven, and run unattributed.
  Accesses on other application threads during the round, a thread started in unwoven code, a
  `ForkJoinTask` whose `compute` or `exec` is in unwoven code, a `SubmissionPublisher`'s subscriber (#2293), or a task
  given to `execute` on a `ThreadPoolExecutor` subclass that overrides `execute`, `remove`,
  `shutdownNow`, `beforeExecute` or `afterExecute` outside `includes=`, or on a pool with a
  `PriorityBlockingQueue`, a `DelayQueue` or a queue built from scratch (#2227), included, are treated as
  noise and dropped; so are the tasks of a pool whose `RejectedExecutionHandler` is made outside
  `includes=`, or is a reference to another class's method or to one a subclass can override (#1238); and so are
  the tasks of a `ScheduledThreadPoolExecutor` subclass with an `execute`, `submit`, `invokeAll`, `invokeAny`,
  `newTaskFor` or scheduling method of its own, as Netty's `UnorderedThreadPoolEventExecutor` has, or a
  `decorateTask` outside `includes=`, and of a `ForkJoinPool` subclass (#2294). To observe a `ThreadPoolExecutor`'s task, the run's
  `execute` queues a wrapper around it. The woven `shutdownNow`, `remove` and `getQueue()` give back
  and find your own task, and a woven `beforeExecute`, `afterExecute` or `rejectedExecution` is handed
  it (#1173). A queue you cast to its own class, or read with `super.getQueue()`, is the pool's own and
  holds the wrappers. The
  shared-instance hooks (a `MessageDigest`, a `Calendar`, a `SimpleDateFormat` and the rest) reach
  the same threads: a thread started through a woven start works for the run of the thread that
  started it until that run is analysed, and a pool thread for the run that handed it a task or
  stage function while it runs it (#834). So do the hooks of the detectors that judge one event on
  the thread it happens on: `System.gc()`, a sleep under a lock, an unlock after a failed `tryLock`,
  a read-to-write lock upgrade, `obtrudeValue` or `obtrudeException`, and a reassigned monitor field
  (#1339), and a `CountDownLatch.await` that timed out. A thread started and left running, an `offer`
  whose `false` nobody read, and a value swapped out and back (`THREAD_LEAKS`,
  `DAEMON_THREAD_HYGIENE`, `BLOCKING_QUEUE`, `ABA_PROBLEM`) count on such a thread too (#2277), the last
  only when the task, stage function, run of a periodic task or coroutine step that swaps is the one that
  read, inline work included on a worker alone (#2280), and so do
  nested locks, which `LOCK_ORDER` judges by what orders the two threads (#2276). Two detectors that judge what a thread left
  behind follow it with a condition, because a started thread may outlive the run: a
  `ReentrantLock` such a thread still holds is reported only when the lock itself names a holder
  that has ended or idles in its pool, and a `wait` that returned without reaching its loop's
  back-edge only once the thread has ended, idles in its pool or has waited again (#1339). A
  `notify`, a `signal` and a `countDown` on such a thread are recorded as they happen, and a
  `wait` or `await` that began after a signal nobody was waiting for is judged on the same
  condition as the wakeup (`MissedSignalDetector`, `ConditionVariableDetector`). What stays
  unjudged is a helper thread still blocked when the run is analysed, in a `wait`, an `await` or
  a `CountDownLatch.await`: it may be signalled or counted down after the run, so it is neither a
  lost signal nor a missing countdown (`LatchMisuseDetector` records such a thread's await only
  once it has come back). A fork-join worker that waits inside a task of the run, in a woven `join`, `get`, `invokeAll` or
  `helpQuiesce`, works for nobody meanwhile, unless what it helps with was handed over in a run (#2290). That goes for a wait inside the JDK: a
  `get` or `join` the program wrote itself is its own work, and so is what the thread helps with in a `super.get()` there. In a wait in unwoven code, or in a
  terminal operation of a parallel stream, what it helps with counts as the run's, which can only add a
  finding. A thread started in unwoven code is never attributed: telling it apart would need a
  check on every access or an inherited attribution that pool threads would carry into later runs.
  The same holds for a task that unwoven code hands to a pool: the JDK's `HttpClient` hands a
  request body publisher to its executor inside the JDK, so Apache CXF 4.2.4's
  `HttpClientBodyPublisher.contentLength`, which reads a field with no lock while the synchronized
  `close()` nulls it, drew no finding in a stress test that hit the resulting
  `NullPointerException` once in 4,800 async GETs in each of two runs (under
  `fields=true;collections=true`; 0 with the agent off or default). The same calls made on the
  workers are reported as an unlocked read in a round where another thread wrote under a lock
  (#1997), with the released 1.15.0 agent on CXF's own class as on a fixture, and
  `NullCheckThenDereferenceWeavingTest` pins both that and the miss (#2096). Opting in with
  `-Dasynctest.attributeUnownedThreads=true` counts an agent event on a thread no run owns as the
  run's while no other `@AsyncTest` run has been in progress at any moment of this one, which
  reports this race (`UnownedThreadAttributionWeavingTest`). It is off by default because such a
  thread may be one an earlier test left running, and its access would then be reported in the wrong
  test. Once another run overlaps, even briefly, the run attributes nothing more, and the thread
  running the run (its `@BeforeEachInvocation` and `@AfterEachInvocation` hooks, listeners) is
  never counted. Only `@AsyncTest` runs are counted as overlapping, so under JUnit parallel execution
  an ordinary `@Test` running woven code beside the run would be attributed to it: with
  `junit.jupiter.execution.parallel.enabled=true` the option is refused and the run logs
  `runner.telemetry.unowned-refused` once (#2252). `@Isolated` and `same_thread` mode defaults do
  not lift the refusal, since other classes may still run beside the run; disable parallel execution
  for the suite that needs the option. A run started with `AsyncTestRunner.run` is never refused,
  even from inside a JUnit test, since it has no `ExtensionContext` to read: use the option there
  only in a suite that runs serially. What is attributed are the field accesses and the queue hand-off and
  `StampedLock` optimistic-read marks, and what every detector the agent's hooks reach (collections,
  shared instances, executors, locks, latches, coroutines) sees on such a thread, with the threads and
  tasks it starts or submits (#2253, `UnownedCollectionAttributionWeavingTest`). Those adopted
  threads and tasks stay the run's after an overlap begins; only new strangers stop being
  attributed. A thread the runner's own thread starts through woven code, in a
  `@BeforeEachInvocation` hook or a listener, is a stranger too. A stranger's death never fails the
  run, and the `AsyncTestContext` accessors still refuse it. A run that attributed field events logs
  `runner.telemetry.unowned-attributed` with the count; the field findings stay
  `AtomicityValidator`'s, graded `PROMPT`, and the others keep their own detector's grade.
