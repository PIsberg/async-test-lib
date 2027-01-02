# Attaching the agent

Part of the [Agent Instrumentation Guide](../AGENT.md).

## 3. How to attach (at startup, as a runtime fallback, or three explicit ways)

The agent JAR (`async-test-agent`, not the library JAR — the manifest moved there in the
module split) is the agent-capable artifact: its `MANIFEST.MF` declares `Premain-Class`,
`Agent-Class`, `Can-Retransform-Classes: true`, and `Can-Redefine-Classes: true`.

### 3.0 Recommended: at startup, from the build

Start the test JVM with `-javaagent:` and every class loads already woven. This is the route
[JEP 451](https://openjdk.org/jeps/451) endorses: loading an agent into a running JVM prints a
warning on JDK 21 and later, and a future JDK will refuse it by default. The build has to name the
agent jar's path, which the README quick start does with a plugin for Maven and a configuration for
Gradle. Those snippets are builds CI runs: the Maven one is
[`consumer-fixture-langs/quickstart-plugin`](../../consumer-fixture-langs/quickstart-plugin), the Gradle
one [`consumer-fixture-langs/quickstart`](../../consumer-fixture-langs/quickstart), and
`QuickStartAgentSnippetTest` fails if a snippet and its fixture drift apart. Each fixture's test fails
unless the agent arrived by `-javaagent:` and found the README's race.

The quick start passes `fields=true,collections=true,includes=com.example`: field instructions and
collection calls, woven only in classes under your own package prefix, so JUnit and the build tool
stay unwoven.

**Build plugins (#1045).** One block each, in place of the wiring by hand. The Maven plugin is on Maven
Central with every release from 1.14.0 on. The Gradle plugin is not on the Gradle Plugin Portal yet
([#1114](https://github.com/PIsberg/async-test-lib/issues/1114)), so the README's Gradle quick start
still wires the agent by hand ([#1100](https://github.com/PIsberg/async-test-lib/issues/1100)):

- Gradle, [`async-test-gradle-plugin`](../../async-test-gradle-plugin): `id("se.deversity.async-test")`
  plus `asyncTest { includes.add("com.example") }`. It adds an `asyncTestAgent` configuration,
  defaulting to `async-test-agent` of the plugin's own version, and puts the `-javaagent:` argument
  on every `Test` task through a `CommandLineArgumentProvider`, which declares the jar and the
  options as inputs and works with the configuration cache.
- Maven, [`async-test-maven-plugin`](../../async-test-maven-plugin): the goal `prepare-agent`, with
  `<includes>`. Like `jacoco:prepare-agent`, it appends to the `argLine` property instead of
  owning it, so the two agents compose in either order with no surefire configuration. A surefire
  `<argLine>` of your own replaces the property, so start it with `@{argLine} `. The goal takes the
  agent jar from the project's own `async-test-agent` test dependency.

`fields` and `collections` default to `true` in both, and leaving `includes` empty passes none,
which weaves every class the agent may touch; a run that then wove many classes outside the test's
package prints a line that says so ([diagnostics](diagnostics.md), #2352). [`consumer-fixture-langs/quickstart-plugin`](../../consumer-fixture-langs/quickstart-plugin)
runs the quick start through each one, the Maven build beside JaCoCo's agent, and fails unless both
agents arrived and the race was reported.

#### The same by hand, in Maven

For a build that cannot add the plugin. `dependency:properties` puts the agent jar's path in a
property, and surefire's `argLine` hands it to `-javaagent:`. If JaCoCo or another plugin also sets
`argLine`, start the line with `@{argLine} ` so both agents load.

<!-- agent-maven-by-hand: kept equal to consumer-fixture-langs/quickstart/pom.xml -->
```xml
<plugin>
    <groupId>org.apache.maven.plugins</groupId>
    <artifactId>maven-dependency-plugin</artifactId>
    <version>3.11.0</version>
    <executions>
        <execution>
            <goals><goal>properties</goal></goals>
        </execution>
    </executions>
</plugin>
<plugin>
    <groupId>org.apache.maven.plugins</groupId>
    <artifactId>maven-surefire-plugin</artifactId>
    <configuration>
        <argLine>-javaagent:${se.deversity.async-test-lib:async-test-agent:jar}=fields=true,collections=true,includes=com.example</argLine>
    </configuration>
</plugin>
```

### 3.0.1 Fallback: loaded at runtime by the runner

With the `async-test-agent` artifact on the test classpath but no agent started with the JVM, the
runner loads it into the running JVM before the first round of the first `@AsyncTest`. Which
arguments it uses:

| `-Dasynctest.agent` | Agent on the classpath | What the runner does |
|---|---|---|
| unset | yes | loads it with `fields=true,collections=true,includes=<the first three segments of the test class's package>`; for `AsyncTestRunner.run`, the body's class's package |
| unset | no | nothing, and logs nothing |
| `off` or `false` | either | nothing |
| any other value, `""` included | either | loads it with that value verbatim, as after `-javaagent:...=` |

The runner does nothing when an agent is already running, attached with `-javaagent:` or by a
`selfAttach` in setup: explicit configuration always wins. A body run through `AsyncTestRunner`
is scoped by the package of the body's own class, since the invocation names the library's holder
class ([#1042](https://github.com/PIsberg/async-test-lib/issues/1042)): a Java, Kotlin or Scala
lambda and a Clojure `reify` are compiled into the caller's package or namespace. A dynamic-Groovy
closure coerced to `AsyncTestRunner.Body` is a JDK proxy in `jdk.proxyN`, so for a proxy body the
runner takes the first caller frame outside itself, the JDK and the Groovy runtime instead, which is
the test or specification ([#1068](https://github.com/PIsberg/async-test-lib/issues/1068)).
`consumer-fixture-langs` proves each language under Maven and Gradle. A test class or a body in the default package gets no default, because there is no
project package to scope the weaving to. The log line
`runner.agent.attached source=classpath mode=runtime args="..." hint="..."` names what was chosen and
points at the startup route.

It is a fallback, not a setup. Checked on 2026-10-19 with a program that calls `selfAttach` and
nothing else: on JDK 21.0.9 and on JDK 26 the load succeeds and the JVM prints four `WARNING` lines,
the last one "Dynamic loading of agents will be disallowed by default in a future release". Started
with `-XX:-EnableDynamicAgentLoading`, which is that future default, the same JDK 26 refuses it,
`selfAttach` throws (`SelfAttachRefusedTest` reproduces this), and the runner logs
`runner.agent.attach.failed reason=attach-refused` and runs uninstrumented: the README's example
would report nothing again. `-XX:+EnableDynamicAgentLoading` in the test JVM's arguments silences
the warning and keeps the fallback working on such a JDK, but a build that can add a JVM argument
can add `-javaagent:` instead.

Measured with this fallback on 2026-10-19 (Windows 11, JDK 26, five runs each way): the load and the
retransformation of the already-loaded classes took about 0.6 s, once per JVM. A body making 200
synchronized calls on a map-backed service, at `threads = 10, invocations = 100`, took 3.4 s with the
agent and 1.1 s with `-Dasynctest.agent=off`, so woven code ran roughly three times slower in that
hot loop. The startup route skips the retransformation; the woven code is the same.

If the artifact is missing while the property is set, or the JVM refuses the load, the runner logs
`runner.agent.attach.failed` once and continues without instrumentation rather than failing the
suite.

The three ways below are the explicit forms.

### 3.1 Launch flag (static attach), plain

```
-javaagent:async-test-agent-<version>.jar
```

Routes through `AsyncTestAgent.premain(String, Instrumentation)` before `main()` runs. Every
class loaded afterwards is woven at load time. `premain` retransforms nothing at install, since
nothing of yours has loaded yet; a class can still be woven again later, which is how a caller
learns that its wait helper turned up after it (#715).

In both modes the agent decorates each class rather than rebasing or redefining it: every
weaver is an ASM visitor and none intercepts or adds a method, so what the visitors leave alone
stays as the compiler wrote it. A rebase first describes every
method generically, which fails on the static `-impl` methods kotlinc gives a generic value class
(their signatures name the class's type variable). kotlinx.coroutines'
`internal.SegmentOrClosed` was left unwoven that way, with
`Failed to instrument ... Cannot resolve S`, before 1.15.0
([#1467](https://github.com/PIsberg/async-test-lib/issues/1467)). A redefinition writes the class
again from a description of it, and a local class or a Groovy closure described from its bytes comes
out as an anonymous class.

In both modes the agent describes only the methods a class declares, not the ones it inherits: no
weaver overrides or implements a method, so the inherited-method graph was never read, and building
it resolved every supertype's generic signature. A shaded or minimized library can leave a signature
that passes type arguments to a supertype that no longer declares them. Armeria's shaded Guava
(`MapMakerInternalMap$WeakKeyStrongValueEntry`) was left unwoven that way, with
`Failed to instrument ... MalformedParameterizedTypeException` on every start, before 1.15.1
([#1985](https://github.com/PIsberg/async-test-lib/issues/1985)).

### 3.2 Launch flag with arguments

```
-javaagent:async-test-agent-<version>.jar=includes=com.myapp;excludes=com.myapp.dto,debug=true
```

Everything after the `=` is the `agentArgs` string, parsed by `AgentOptions`. The grammar:

| Key | Value | Effect |
|-----|-------|--------|
| `includes` | one or more name prefixes | Instrument **only** types whose fully-qualified name starts with one of the prefixes (narrows the positive match). |
| `excludes` | one or more name prefixes | **Never** instrument types whose name starts with one of the prefixes (appended to the built-in ignore matcher). |
| `debug` | `true` / `false` | `debug=true` turns on verbose diagnostics (see [Diagnostics](diagnostics.md#6-diagnostics)). Any other value, or absence, keeps the default errors-only logging. Case-insensitive. |
| `fields` | `true` / `false` | `fields=true` also weaves **direct field instructions**, so a field touched only inside a method body — the `count++` in an `increment()` — produces events. Off by default; see below. Case-insensitive. |
| `collections` | `true` / `false` | `collections=true` rewrites the collection calls an instrumented type makes, so the **collection instance** reaches the detectors that are keyed by instance. It is what makes a class whose state lives in a `HashMap` visible at all. Off by default; see below. Case-insensitive. |
| `arrays` | `true` / `false` | `arrays=true` also weaves **array element loads and stores**, so a race on `counter[0]` is judged like one on a field, element by element (#1250). Off by default, and not implied by `fields=true`; see below. Case-insensitive. |
| `synchronizedMethods` | `true` / `false` | `synchronizedMethods=true` turns each **`synchronized` method** of a matched type into a `synchronized` block as the class loads, so `controlledSchedule` decides who enters it ([#2113](https://github.com/PIsberg/async-test-lib/issues/2113)). Needs `fields=true`, `collections=true` or `arrays=true`, and the agent from the start of the JVM; see below. Off by default. Case-insensitive. |

**Separators and multi-values.** Entries are separated by `,` **or** `;`. A bare token (no
`=`) is appended to the **most recently named key**, so a single key can carry several
values:

```
includes=com.myapp;com.other        # two include roots
includes=com.myapp,debug=true        # include + a flag
```

An `includes=` entry that has woven no class by the end of a run is named once per JVM in a
stderr line beside the reports ([diagnostics](diagnostics.md), #2044, #2066): a typo there otherwise
produces a run that is clean because nothing was looked at. Likewise, the first run with no findings
in a JVM whose agent has `fields=true` or `collections=true` off prints one stderr line naming what
was therefore not analysed (#2045).

Lock calls (`ReentrantLock`, `ReadWriteLock`, `StampedLock` and anything else used as a
`java.util.concurrent.locks.Lock`) are woven with `fields=true`, `arrays=true` or `collections=true` (#1869),
and so is a close that releases a lock its owner held. A field or an array element guarded by such a lock is
therefore read as guarded in each of these modes.

**`fields=true`: what it buys and what it costs.** Accessor weaving binds `Advice` to method
entry, so it can only see a field reached *through* a getter or setter. A bare `count++` inside a
method compiles to `GETFIELD` / `PUTFIELD` with no method call to bind to, and that is the most
common shape of a real race — it is why the README's own counter example reported nothing before
this option existed. `fields=true` instruments the instruction stream instead, inserting a
stack-neutral, branch-free observation call before each field instruction, and for a volatile field
a second one that hands the value to the happens-before model: just before a store, and just after
a load ([#742](https://github.com/PIsberg/async-test-lib/issues/742)). Every plain reference load gets that second call too. An object stored into a field under a lock
and loaded from the same field of the same object under the same lock is a hand-off, ordered like a
queue element, because the reader has the object only because the store put it there
([#1247](https://github.com/PIsberg/async-test-lib/issues/1247)). The call goes after every
reference load, not only in methods that visibly lock, because a helper in another class may run
inside its caller's `synchronized` block with nothing in its own code showing a lock
([#1754](https://github.com/PIsberg/async-test-lib/issues/1754)). Under no lock it returns at once.
On Spring Security's BCrypt, a loop of such loads, it made a hash about 5% slower (148 to 155 ms).
An object can also be changed in place while it sits in the field. Netty's listener list works this
way: each add finds the list in the promise's field and changes it under the promise's lock. Later,
one thread takes the list out of the field under the same lock, leaving `null`, and reads it after
letting go. So the library remembers each object a thread loads from a field under a lock, and when
the thread lets go of that lock, it publishes what the thread did. A thread that then stores
something else into the field under the same lock has taken the object out, and it is ordered after
every one of those uses. That holds in every schedule: once the object is out of the field, nobody
can load it from there to change it
([#1814](https://github.com/PIsberg/async-test-lib/issues/1814)). A thread that only reads the
object and leaves it in the field gets nothing from this, since another add may still follow.
The same holds for an array: a reference element store (`AASTORE`) and load (`AALOAD`) get a call
around them, so an object put into an array under a lock and taken from the same array under the same
lock is ordered after everything its last owner did. That is how an object pool kept in an array
hands its objects over (greenrobot EventBus's `FIND_STATE_POOL`, Apache Velocity's `SimplePool`),
and any element of the array counts, since a pool puts an object back in whichever slot is free
([#1596](https://github.com/PIsberg/async-test-lib/issues/1596)). The calls go around every one, like
the field's, since a helper in another class may run under its caller's lock
([#1815](https://github.com/PIsberg/async-test-lib/issues/1815)). That costs about 1 ns per access:
sorting 1,000 elements held in local variables went from 48 to 100 microseconds, and a heap kept in a
field, whose field calls cost far more, did not change. With `collections=true`, the same goes for a plain list or map, one that orders nothing by
itself, such as an `ArrayList`, `LinkedList` or `HashMap`
([#1752](https://github.com/PIsberg/async-test-lib/issues/1752)). An object put in under a lock and
taken out of the same list or map under the same lock is ordered after everything its last owner did,
whichever calls did it: `add`, `addAll`, `set`, `put`, `putAll`, `putIfAbsent`, `compute`, `merge`
or `replaceAll` on the one side, and `get`, `remove`, `peek`, an iterator, `forEach`, `stream`,
`toArray`, the value a `put` replaced, or an `addAll` into another collection on the other. A walk of a
map's `values()` or `entrySet()` counts when the thread took that view last. A copy, `new ArrayList<>(pool)` or
`List.copyOf(pool)`, takes every object as well ([#2374](https://github.com/PIsberg/async-test-lib/issues/2374)).
Under no lock this costs nothing.

A busy pool also works ([#1753](https://github.com/PIsberg/async-test-lib/issues/1753)). A lock
remembers its last four put-backs for each field or container. When an older put-back drops out of
that window, the object remembers it instead, for up to four containers per object, so an object
that sat in a pool of 16 is still handed over when it is taken again. The object is held weakly,
and each field or container remembers at most 4,096 objects this way.

A thread that reads the same field of the same object again, with nothing changed in between (its
locks, its ordering clock, the round, any access of the object by another thread), does not send the
read to the detectors again, because they would drop it
([#1729](https://github.com/PIsberg/async-test-lib/issues/1729)). What is left is the cost of looking.
Measured on 2026-12-04 (Windows 11, JDK 27): a Spring Security BCrypt hash of strength 6, which
does little but read fields, took about 1,100 ms in a run before this and about 150 ms after it;
without the agent it takes 7 to 9 ms. Looking the thread up once per read instead of three times or more
([#1798](https://github.com/PIsberg/async-test-lib/issues/1798)) took off about another tenth: medians of
176 and 161 ms over eight JVMs each, alternated (2026-12-22, same machine). A profile shows no single hot
spot after that, so a loop that only reads fields is still slowed down a lot.

Code that writes many fields from many threads pays most, because every field event is analysed on
one thread ([#1973](https://github.com/PIsberg/async-test-lib/issues/1973)). Eight workers each
scanning the classpath with ClassGraph 6.0.3 (`includes=` the test and ClassGraph's packages, 25
rounds) took 8.6 s with the agent off and 8.0 s at default. With `fields=true` they took 178 s
(measured 2026-12-08, Windows 11, JDK 27, 16 cores), about 20 times as long. A JFR profile of that
run put 39,381 of 61,005 samples in worker threads waiting for room in the event buffer (16,384
slots), while the drain thread that feeds the detectors was busy throughout, spread over many map
lookups in `AtomicityValidator` with no single hot spot. A budget sized for the plain run then
ends in a `RoundTimeoutError` that reads like starvation. Give such a run about 20 times its usual
`timeoutMs`, or keep `fields=true` to your own packages with `includes=`. Since 1.17.0 the validator
records an event in about half the time, which the 178 s predate; making the drain faster is
[#2068](https://github.com/PIsberg/async-test-lib/issues/2068).

With `collections=true` every `launch` and `async` in `includes=` is followed, so a coroutine still
active after the test's teardown is reported (`UNSTRUCTURED_COROUTINE_LEAK`,
[#2193](https://github.com/PIsberg/async-test-lib/issues/2193)). One launched inside a static
initializer, a Kotlin `object`'s for example, is left out: it lives as long as its class. So is a
coroutine whose `Job` has that one among its parents, launched later on a thread of the run (1.17.0,
[#2214](https://github.com/PIsberg/async-test-lib/issues/2214)); one it launches in a scope of its own is not
recognised without `fields=true`.

With `collections=true` every call to a `native` method in `includes=`, and every call through a
handle a `Linker.downcallHandle` there made, is timed on the virtual thread that makes it, so a
virtual thread holding its carrier in a blocking JNI call or FFM downcall is reported
(`VIRTUAL_THREAD_NATIVE_CARRIER_HOLD`, [#2195](https://github.com/PIsberg/async-test-lib/issues/2195)).
The JDK's own native methods are left alone. Whether a call is native is read from the type the
call names and its superclasses, so a native method a subclass inherits is timed through it, but a
call typed to a supertype whose method is not `native` is not timed even when it
reaches a native override (sqlite-jdbc's `DB.step`, implemented natively in `NativeDB`). That is an
accepted limit ([#2198](https://github.com/PIsberg/async-test-lib/issues/2198)): timing the override
itself would mean renaming the native method, which breaks JNA's direct mapping of that class.
Bracket such a call with `recordNativeEnter` and `recordNativeExit`.

With `collections=true` every call in `includes=` to a `ZipFile`'s or `JarFile`'s operations and
`close()` is bracketed, so a zip read after, or during, another thread's close is reported
(`CONCURRENT_CLOSE_RACE`, [#2180](https://github.com/PIsberg/async-test-lib/issues/2180)). A zip's
close is idempotent, so two closes are never a finding on their own. A `Deflater` or `Inflater` is
bracketed the same way, `end()` (or JDK 25's `close()`) being its idempotent close, so one used after or while another
thread ends it is reported too ([#2200](https://github.com/PIsberg/async-test-lib/issues/2200)). So is a
`RandomAccessFile` one thread closes under another's `seek`, `length` or any
read or write of its own (not one through `getChannel()`), whose
`IOException` a store that logs it turns into a lost write
([#2206](https://github.com/PIsberg/async-test-lib/issues/2206)). So is a `Scanner` one thread closes
while another calls its `hasNext`, `next`, `hasNextLine`, `nextLine` or `int` and `long` reads, which
then throw `IllegalStateException`. So is a `Formatter` closed while another thread calls its `format`,
`flush`, `out`, `locale` or `toString` through a variable typed `Formatter`, which then throw
`FormatterClosedException` (`String.valueOf`, string concatenation and a `Flushable`-typed `flush` are not followed). Any of the six closed through a
`Closeable` or `AutoCloseable`, as a `closeQuietly(Closeable)` helper in `includes=` does, counts as
closed. A subclass's close does not count, save that of a `ZipFile` subclass that inherits it; other streams and channels need their own records.

With `fields=true` a commons-pool2 pool's woven `borrowObject` and `returnObject` and every woven
access to a field of the object it lent are a lease and its uses, so a connection read after it was
returned is reported (`POOLED_OBJECT_USE_AFTER_RETURN`,
[#2183](https://github.com/PIsberg/async-test-lib/issues/2183)). The pool's own factory callbacks
inside those calls are left out. Without `fields=true`, the default mode included, the calls on an
object whose class is in `includes=` are its uses instead: its getters and setters
([#2201](https://github.com/PIsberg/async-test-lib/issues/2201)) and its other non-private instance
methods ([#2207](https://github.com/PIsberg/async-test-lib/issues/2207)), so a `query()` on a
returned session is reported. `toString`, `equals`, `hashCode`, `compareTo`, `finalize` and a `close()`
with no argument are no use: a caller may log, compare or close what it gave back. A field read
directly needs `fields=true`, and a class outside `includes=`, a driver's connection say, has to be
named there. In every mode the pool itself is asked before a use is reported, since a borrow through
`pool::borrowObject` or outside `includes=` is not seen. On a module path the agent opens the pool's
`pool2.impl` package to the library for that (1.17.0,
[#2211](https://github.com/PIsberg/async-test-lib/issues/2211)). A pool that still cannot be read, a release
that keeps its objects another way for instance, reports nothing, and the run names it once in
`runner.telemetry.pool-unreadable` at INFO. Nor is a use reported while another thread holds the next
lease, which that thread may have handed on.
The hook at a method's entry costs one volatile read until a commons-pool2 pool has lent an object in
the JVM; from then until the JVM ends, 2 to 4 ns a call on a run's thread (Windows, 16 cores, a method
of 1.3 ns).

With `fields=true` every kotlinx `FlowCollector.emit`, `send`, `receive`, `close` and `cancel` in
`includes=` is followed across its suspension, so two coroutines inside one collector's `emit` and a
coroutine left suspended on a channel nobody closed are reported
(`KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY`, [#2194](https://github.com/PIsberg/async-test-lib/issues/2194)).

With `fields=true` the agent also weaves the handlers of suspend functions in `includes=`, so a
coroutine that catches its own cancellation and goes on is reported (`COROUTINE_CANCELLATION_SWALLOWING`,
[#2192](https://github.com/PIsberg/async-test-lib/issues/2192)), and one call in kotlin stdlib, whatever `includes=` says:
`BaseContinuationImpl.resumeWith` calls `invokeSuspend` to run every step of every coroutine,
and that call goes through a library hook that marks which coroutine the thread is running for the
step's length. `AtomicityValidator` then reports a lost update between two coroutines that share
one thread, a read, a suspension and a write after another coroutine's write
([#1007](https://github.com/PIsberg/async-test-lib/issues/1007)), unless every one of those
accesses held the monitor of the field's owner, which is how kotlinx guards its own event-loop
state ([#1574](https://github.com/PIsberg/async-test-lib/issues/1574)). The coroutines' own code must be in
`includes=` for its field accesses to be recorded, and kotlinx.coroutines too when they run on
its dispatchers, whose threads are handed to the run through kotlinx's woven `execute`. A step on a
shared `Dispatchers.Default` or `IO` worker that works for no run is lent the run its coroutine, or
its nearest remembered ancestor, was built or first stepped in on one of the run's threads, or the
run whose thread a `runBlocking(Dispatchers.Default)` holds, so the coroutine feeds above hear it too;
a coroutine keeps the run that built it, one a static initializer starts belongs to no run, and
nothing is lent once that run's analysis has started
([#2202](https://github.com/PIsberg/async-test-lib/issues/2202)). The start is seen in kotlinx itself,
in `AbstractCoroutine.start`, again whatever `includes=` says, so a `produce`, a `launchIn` or a
`flowOn` counts as much as a `launch`
([#2205](https://github.com/PIsberg/async-test-lib/issues/2205)). Where
kotlin stdlib sits in a named module (`kotlin.stdlib` on a module path), the agent first gives it a
read edge to the library and opens `kotlin.coroutines.jvm.internal` to the library's module alone,
since the hook opens the protected `invokeSuspend` to make the call; if it cannot, the class is
left unwoven and no step is marked
([#1468](https://github.com/PIsberg/async-test-lib/issues/1468)). A `long` or `double` takes
the two-slot copy instructions rather than `DUP` and `SWAP`; `WideOperandWeavingTest` weaves a class
with every field width, volatile and plain, static and instance, through the full
`fields=true,collections=true` chain and checks that it verifies and computes what the unwoven class
does ([#1147](https://github.com/PIsberg/async-test-lib/issues/1147)).

The same observation call is a scheduling point of a controlled schedule
(`@AsyncTest(controlledSchedule = true)`): before each woven field instruction the round may hand
over to another worker, in an order the replay seed decides, so the read and the write of a bare
`count++` are two places a lost update can be made to happen and replayed
([results-and-practices.md](../usage/results-and-practices.md#reproducing-a-failure)). Every call
the agent substitutes, a collection call under `collections=true` or an atomic one under
`fields=true`, is a point too, so a `containsKey` then `put` on a shared map is split and replayed
the same way with no field access between them
([#1023](https://github.com/PIsberg/async-test-lib/issues/1023)). Entering a monitor and taking a
`ReentrantLock` or a write lock are points that name the lock, and the schedule knows which worker
holds it, so a worker paused inside a critical section is never handed a peer that would only
block on it: a `synchronized` or locked increment replays with no escape
([#1022](https://github.com/PIsberg/async-test-lib/issues/1022)). A `synchronized` method takes its
monitor before its first woven call, so a peer can still block entering one; the schedule sees it
blocked on a monitor a paused worker holds, hands the monitor over at that worker's release and
lets the peer go on only at its turn, so two workers contending a `synchronized` method replay
too
([#2112](https://github.com/PIsberg/async-test-lib/issues/2112)). Two or more blocked on one
monitor at once, or a worker that enters it again before the one it was handed to wakes, count as
escapes, since the JVM decides who gets it. The line that names the seed then says how many escapes came
of that, and `synchronizedMethods=true` puts an end to them
([#2113](https://github.com/PIsberg/async-test-lib/issues/2113), below). Read locks, other `Lock`
implementations and `StampedLock` are plain points, since they may be shared. With `fields=true` or `arrays=true` and no `collections=true`
the schedule leaves lock calls out: `Condition.await` is woven only with `collections=true`, so it could
not tell when a waiter has let its lock go (#1869). `Object.wait` is woven there too, for the
schedule alone, since monitor entries are ([#2218](https://github.com/PIsberg/async-test-lib/issues/2218)). A woven
`Object.wait` or `Condition.await` hands the waiter's hold back for the wait, and a worker
re-confirms its own holds at each point, which catches a monitor left by an exception out of a
`synchronized` method ([#1048](https://github.com/PIsberg/async-test-lib/issues/1048)). A
wait the agent does not weave (a class outside `includes=`, a `super.wait()`, a write lock's condition) is
noticed once the waiting worker has escaped, and its hold is dropped until it is back
([#2220](https://github.com/PIsberg/async-test-lib/issues/2220)); the exception is a monitor waited on by a
virtual thread the body started, which keeps the monitor from its peers while any other worker can run.
No public JDK call names the monitor a virtual thread waits on, so this stays: put the class that waits
inside `includes=`, where the wait is woven and hands the monitor back itself
([#2222](https://github.com/PIsberg/async-test-lib/issues/2222)). When no ready worker can proceed, the round is handed out anyway, and
`runner.schedule.round` counts it as `fallbacks=`. A thread the body starts with a
woven `Thread.start` (or a `Thread.Builder`) joins the round at its first point, under a slot the
order of the starts decides, and an untimed `join` on it waits inside the schedule, so a worker
racing its own child is split and replayed like two workers
([#1024](https://github.com/PIsberg/async-test-lib/issues/1024)). A task handed to one of the
JDK's executors through a woven `submit`, `execute`, `supplyAsync` or `runAsync` is adopted the
same way: it joins the round when it starts on the pool thread and leaves when it ends, so the pool
thread carries nothing into its next task, and a woven `get` or `join` on its future waits inside
the schedule ([#1049](https://github.com/PIsberg/async-test-lib/issues/1049)). A task the executor
rejects is dropped from the round, one it has not started within the stall bound escapes, and a task
run inline on the submitting worker, under a caller-runs policy, is part of that worker's turn. A
`get` or `join` on a future that is done already, cancelled while its task was queued or completed
by hand, is a plain point: the executor will skip that task, so it is dropped from the round as a
rejected one is, instead of being waited for until the stall bound counts an escape
([#1514](https://github.com/PIsberg/async-test-lib/issues/1514)). A
task given to an executor outside `java.util.concurrent` runs outside the schedule, and so does one handed over
through `invokeAll`, `invokeAny`, `schedule`, `completeAsync` or an `ExecutorCompletionService`: its accesses are the
run's (#2290), its turn is not. When one starts while a round is open, `runner.schedule.round` counts it as
`outside=`, and the failure line does not promise that the seed replays
([#2297](https://github.com/PIsberg/async-test-lib/issues/2297)). A task of an executor outside `java.util.concurrent` is not
seen to start: it is counted once it reaches a woven call, if the agent saw a worker hand it over and its class is not one
of the JDK's. Otherwise the line that names the seed names its thread
([#2321](https://github.com/PIsberg/async-test-lib/issues/2321)).

The call carries the receiver, so the analysis can tell six threads racing on one object from six
threads each using their own, and — for a store of a reference type — the value being stored. That
last one is what lets the atomicity model tell an idempotent value apart from a side effect: a
double-submit converges on its field exactly like a view cache does, and the difference is only
visible in what the stored object does afterwards
([#326](https://github.com/PIsberg/async-test-lib/issues/326)). An instance reference store is the
shape where the value is already on the operand stack in argument order, so `DUP2` reaches it in
two instructions with nothing to undo. A static reference store needs one instruction more,
`DUP; LDC class; SWAP`, because the value sits alone with the class constant pushed above it
([#337](https://github.com/PIsberg/async-test-lib/issues/337)); without that, class-scope
lazy-init was the one double-submit shape the value evidence could not reach. Every other shape
passes `null`, which the analysis reads as "not known" rather than as evidence. The stored value
leaves the call as an identity hash only. The receiver also travels as itself, because two live
objects can share an identity hash and the atomicity model groups accesses per object: the ring
buffer lends it to the drain for one callback and then clears the slot, and the model keeps it
only weakly, so neither is retained by the telemetry path. What the detectors learned about an
object outlives the object only when it could still say something: once a receiver is collected,
the atomicity model lets go of its accesses if no round saw two threads on it, and a per-instance
detector of its state if it holds nothing to report
([#1595](https://github.com/PIsberg/async-test-lib/issues/1595)), and a read that repeats one of the
same thread's on the same object in the same round, with nothing changed between, is not kept again
([#1620](https://github.com/PIsberg/async-test-lib/issues/1620)). A thread's run of reads that differ
only in their ordering clock keeps its first and its latest read
([#1629](https://github.com/PIsberg/async-test-lib/issues/1629)). The atomicity model looks for
collected objects only when enough has changed since it last looked, because each look reads every
record it keeps ([#1768](https://github.com/PIsberg/async-test-lib/issues/1768)). Objects that stay alive and shared
still cost a record for each thread, round and object read: a body that grows a shared structure
and walks all of it, as the Commons VFS probe does with a folder of 1,800 files, holds hundreds of
megabytes by its last rounds ([#1637](https://github.com/PIsberg/async-test-lib/issues/1637)).

It is off by default because the cost scales with the instrumented surface, not with the number of
accessors: every field read and write in every matched class emits an event. Pair it with
`includes=` so the weaving lands on the code under test rather than on the whole classpath:

```
-javaagent:async-test-agent-<version>.jar=includes=com.myapp,fields=true
```

Fields owned by the JDK, Byte Buddy or this library are never woven, whatever the includes say —
without that, a `System.out` reference in user code would emit on every call, and a field access
inside the telemetry sink would recurse. Static initialisers are skipped too, because emitting
from `<clinit>` can force the telemetry classes to initialise inside another class's
initialisation, and circular class initialisation deadlocks rather than failing.

The methods a static initialiser calls are woven as usual, but what they record while the
initialiser runs is dropped (#1616). The JVM runs a static initialiser once, on one thread, and
makes every other thread that uses the class wait until it has finished, so its writes are not a
race. Lucene's `StringField` sets up two `FieldType` objects this way, by calling their setters,
and those writes used to be reported. To know when a thread is inside, the agent adds two calls to
each static initialiser: `ClassInitHooks.entered()` at the start and `exited()` before each
return. `ClassInitHooks` uses only the JDK, so these calls cannot cause the deadlock above.
A static initialiser that writes into an object other threads already share, without going
through the class, is no longer reported either.

**`arrays=true`: array elements.** Without it no array instruction is woven, so a lost update on a
plain array element (`counter[0]++` on a shared `int[]`, a `long[]` histogram bucket) draws nothing,
while the same update on a field is reported. With it, every element load and store in an
instrumented type is recorded as an access of the array named for its kind and index (`int[3]`),
and judged per element by the same lockset and happens-before rules as a field: each thread on its
own slot is not a race, one slot every thread bumps is, and a slot bumped under one lock is not.
Only the first 256 indices of an array are observed; an access past that is not recorded, which can
miss a race but never invents one. The run counts those accesses: when there were any it logs
`runner.telemetry.arrays-untracked` at INFO with the count, and an atomicity report with findings
ends with a "Not checked" line giving it (#1262). The type initializer is not woven. Array instructions are more
frequent than field instructions in most code, which is why this is a separate opt-in.

What it costs, measured on 2026-11-22 (Windows 11, JDK 27, #1263). A body that bumps slots of a
shared `long[256]` 2,000 times per execution, 4 threads by 50 rounds, 800,000 element loads and
stores a run, all detectors on, three JVMs each: about 30 ms a run with the agent off, about 340 ms
with `fields=true`, and about 845 ms with `fields=true,arrays=true`, so roughly 0.6 microseconds
more per element access in a loop that does little else. Realistic suites barely notice: the
corpus agent-pair lane (its pairs over Guava, Jackson, HikariCP and the JDK) ran 43.9 s without and
43.8 s with `arrays=true` (medians of three), and every pair kept its outcome. So `fields=true` does
not imply it: the cost falls on exactly the array-heavy hot loops where a user would least expect a
field option to apply. Skipping arrays that never escape their method would not change that
picture either, since the costly case is a shared array, which escapes by definition.

**`synchronizedMethods=true`: the seed decides who enters a `synchronized` method (#2113).** The JVM takes
the monitor of such a method from a flag in the class file, before the first instruction, so the agent has no
place to put a scheduling point ahead of it. Two workers still replay under `controlledSchedule` (#2112).
More than two, or one that enters again right away, did not: in a test of four workers that enter one method
three times each, seed 3 gave two different orders. With this option each `synchronized` method of a matched
type is loaded as an ordinary method whose body is a `synchronized` block on the same monitor, `this` or the
class. A block has an instruction for its entry, the agent puts the point there, and the same seed gives
the same order every time. A monitor that an exception leaves is seen to be let go as well.

It changes three things a program can see, which is why it is off by default:

- `Modifier.isSynchronized` answers `false` for such a method.
- The default `serialVersionUID` of a class that declares none is computed from its methods' modifiers, so it
  is another number. That matters only to a test that reads data serialized by a JVM without the option.
- A stack trace names the method's first line for a thread that waits to enter it, where the JVM's own entry
  has no line.

It applies only as a class loads, since the JVM refuses to change a modifier afterwards. Use it with
`-javaagent:` at startup: an agent attached at runtime finds the test's classes, and every type their methods
name, loaded already, and those keep their flags. It leaves out a method in which local 0 stops holding `this`,
which javac does not write, and it does nothing without `fields=true`, `collections=true` or
`arrays=true`, which weave the entry of a block; the agent says so on `System.err`. Without
`controlledSchedule` it buys nothing.

**`collections=true`: reaching state a class does not own.**

Field weaving makes a class's own fields observable. It does nothing for a class that keeps its
state in a collection:

```java
class Registry {
    private final Map<String, Integer> entries = new HashMap<>();   // final: no PUTFIELD to weave

    void record(String key) {                                        // the racing write happens
        entries.put(key, entries.getOrDefault(key, 0) + 1);          // inside java.util.HashMap
    }
}
```

`entries` is assigned once, so there is no field instruction to observe, and the write that races
happens inside `java.util.HashMap`, which is on the ignore list and always will be. Under
`fields=true` this class produces no finding no matter how many threads collide on it. This is not
a corner case: it was measured on real libraries, where three of nine documented-not-thread-safe
classes were silent for exactly this reason ([corpus eval](../analysis/corpus-eval.md)).

`collections=true` rewrites the collection call itself, so the map instance reaches
`SharedCollectionDetector` and its instance-keyed siblings:

```
-javaagent:async-test-agent-<version>.jar=includes=com.myapp,collections=true
```

What is rewritten is an explicit list of rows, the `*SubstitutionTable` classes of the agent: `Map.put/get/remove/containsKey`,
`Map.size/isEmpty/clear`, `Map.compute/computeIfPresent/computeIfAbsent/merge`, `Map.replace/putAll/replaceAll`, `List.sort/replaceAll`, `Collections.sort` and
`Properties.getProperty/setProperty` (#2095),
`Collection.add/addAll/remove/removeIf/contains/clear`, `List.get/set`,
`Queue.offer/poll/peek/remove/isEmpty/element`,
and the `Deque` end-specific offers and takes. Each call becomes a
call to a hook that records and then performs the original operation, so behaviour is unchanged;
`CollectionWeavingEndToEndTest` pins that a woven program still computes the same values.
`EnumMap.put` has a row of its own, because the class narrows the key to `Enum` and a call compiled
against `EnumMap` carries a descriptor the `Map.put` row does not match. `get`, `put` and `remove` of
`com.sun.net.httpserver.Headers` have theirs for the same reason (#2298), and so have its own `add`, `set` and `getFirst` (#2309).
A copy counts as a read of its source (#2374): a constructor of `java.util` that takes the source alone,
`new ArrayList<>(shared)`, a `copyOf`, and the source of an `addAll` or `putAll`. So are Kotlin's `toList`,
`toMutableList`, `toSet`, `toMutableSet`, `toHashSet`, `sorted`, `reversed`, `distinct`, `toMap`, `toMutableMap` and
`toSortedMap` (#2375), and a copy made through a method reference, `ArrayList::new` or `List::copyOf` (#2376). So a
snapshot of a shared list taken under no lock is reported with the writes it races with.

The same option rewrites the blocking I/O calls `BLOCKING_IO_UNDER_LOCK` judges (#2185): `Files`
reads and writes, host-name lookups, `HttpClient.send`, `Socket.connect`, `FileChannel` I/O, JDBC
`DataSource.getConnection` and `execute*`, and reads and writes on a file or socket stream. Each is
recorded only while the thread holds a lock, and a call outside any lock costs one field read. A
stream behind a wrapper such as `BufferedInputStream`, and `Reader`/`Writer` calls, are not seen.
The `FileChannel` and `AsynchronousFileChannel` lock calls are rewritten too, for
`NIO_FILE_LOCK_CONCURRENCY` (#2188); to name the file a channel locks, the agent opens `sun.nio.ch`
to the library. So are the `Selector` calls, `SelectableChannel.register` and the `SelectionKey`
interest setters, for `NIO_SELECTOR_CONCURRENCY` (#2189), and the asynchronous channel reads,
writes and group factories, for `NIO_ASYNC_CHANNEL_CONCURRENCY` (#2190), and the mapped buffer
map, view, accessor, truncate and cleaner calls, for `MAPPED_BYTE_BUFFER_LIFECYCLE_RACE` (#2191), and the
functional-interface calls made under a lock, for `ALIEN_CALL_UNDER_LOCK` (#2184), and
`CompletableFuture.orTimeout` and `completeOnTimeout`, for `DEADLINE_OUTLIVED_MUTATION` (#2186), and
SLF4J's `MDC.get`, `put`, `putCloseable`, `remove`, `clear` and `setContextMap`, for
`ASYNC_CONTEXT_PROPAGATION_LOSS` (#2187), which also reads the `InheritableThreadLocal` calls the
`ThreadLocal` rows already rewrite and, on JDK 25 and later, `ScopedValue.where`, `get`,
`isBound`, `orElse` and `orElseThrow`.

A static initializer's collection calls are not rewritten, as its field accesses are not under
`fields=true`. The JVM runs it once, under the class's initialization lock, and no other thread
reads what it builds until it has returned, so a table it fills cannot race with the reads that
follow. A method reference it stores in a static field, `static final BiConsumer<List<String>, String>
ADD = List::add`, is the exception, since it is called later by any thread (#2381). Two such are still
not seen: one that captures its receiver (`ADD = SHARED::add`), and one put into a field through
something else (`Map.of("add", List::add)`). Nor is one of a class that was initialized before the agent
attached, which keeps the reference it made; an agent given at startup has no such class.

The same goes for a private helper that only the static initializer calls, directly or through
other such helpers, like FreeMarker's `putBI` (#1616). The agent reads the class first to find
them. A helper stays woven when anything else in the class calls it, when the class passes it on
as a method reference, or when the class has nested classes (since Java 11 they can call it too,
from code the agent does not read). Any other method the initializer calls is still woven.

On a `ConcurrentHashMap` a woven `compute`, `computeIfPresent`, `computeIfAbsent` or `merge` holds
a per-key stand-in for the lock the map takes inside the JDK, so a value mutated inside the function
reads as guarded, while the same mutation after a `get` still reports (#1245). A subclass gets the
stand-in only when no class below `ConcurrentHashMap` declares any of the four methods, so the
JDK's own atomic update is the one that runs (#1259). A subclass that overrides one, a
`ConcurrentSkipListMap`, whose `compute` may run the function concurrently, and any other map get
no stand-in. On a plain `HashMap` the four calls are recorded as writes, as a `put` is (#1499).
The same stand-in orders a remapping function after the store it reads (#1540): a `put`,
`putIfAbsent` or `merge` of an absent key, and every `compute`-family call that stores a value,
releases the key's stand-in, and the function of a later `compute`, `computeIfPresent` or `merge`
on that key acquires it before it reads the value it is handed. It is the key's slot that orders,
not the value, so one value stored under two keys still races, and a refused `putIfAbsent` takes
its release back. A map that gets no stand-in orders nothing this way.

A map whose calls are each atomic, a `ConcurrentHashMap`, a `Hashtable` or a
`Collections.synchronizedMap` wrapper, is not a data race on any one call, so
`SharedCollectionDetector` leaves it alone. What goes wrong on such a map is the pair:
`if (!map.containsKey(k)) map.put(k, v)` or `v = map.get(k); map.put(k, v + 1)` from two threads
loses an update. The map hooks hand those pairs to `NonAtomicConcurrentMapUpdateDetector` with no
recording call: a `containsKey` that found the key absent, or any `get`, is held as the calling
thread's pending check, and a `put` or `remove` on the same map and key in the same round completes
it. A `replace(k, v)` that stored acts as a `put` does; `replace(k, old, new)` never completes a pair,
being the compare-and-swap that fixes one, and `Properties.getProperty` and `setProperty` are a
`get` and a `put` (#2095). The pair is reported when two threads complete it in one round with no lock held across both
calls; under the map's own monitor it is atomic and stays silent
(`CheckThenActWeavingEndToEndTest`). A round whose callers all put one shared object is excused;
a boxed primitive such as `Integer.valueOf(1)` or an enum constant is not, since it is the same
instance only because its value is (#996). A round whose every pair followed a check that found
the key absent, and whose callers all put equal values, is graded `PROMPT`, not `VERDICT`
(#1604): that is a memoizing cache filled on a miss, which only computes an equal value twice,
unless the check also decided other work done once, which the agent cannot see. Callers that each
put a new instance of a class with no `equals` of its own, with no change afterwards that the
detector could see (it reads a JDK collection's size, never an object's fields), are `PROMPT` too
(#1693): a cache of built objects, such as Avro's `RecordReader`. Values that differ by their own
`equals` or an array's content, a value used after the put (a bare `Object` or a lock, an
atomic, a future, a synchronizer, an `Appendable`), a JDK collection or map whose size changed
after the put (a multimap's list), and a `get` that found a value and put one derived from it,
stay `VERDICT`. A `size` or `isEmpty` is a check that names no key
(#1249): `if (map.size() < LIMIT) map.put(k, v)` overfills a bounded map when two threads pass the
check together. The thread's next `put` or `remove` on the same map in the same round completes it,
and it is reported when another thread's `put` or `remove` on the map landed between the two with
no lock held from the check through the act, graded `PROMPT`, since the agent cannot see that the
act depended on the check. Under the map's own monitor it stays silent.

A value put back over an invalidation is reported too, on any `Map` (#1945): a thread's `get` or
`containsKey` finds a key absent, another thread's `remove` of that key finds nothing, or it calls
`clear`, and the first thread then `put`s the key, or stores it with `putIfAbsent`, all in one round. A
removal that found an entry does not count, since an eviction is one, nor does a `clear` after the
same thread's `size()` with no keyed call between, which bounds the map, nor the loader's own. A loader that has read a value for the
key since, or let the map compute it, is silent.

Reported on any `Map` as well is an entry a `clear` may throw away unseen (#2013): a thread takes `values()`, `entrySet()` or
`keySet()` of a map, walks it with `forEach`, or copies it with `new HashMap<>(map)`, another thread adds an entry (`put`, `putIfAbsent`,
`computeIfAbsent`, `compute`, `merge`, or `putAll` on a concurrent map of the JDK), and the first thread
clears the map without having stored, looked up a missing key or asked the size in between.

A collection held as a map's value is followed through the same hooks (#1955), on a map whose
`get` has no effect: a JDK `ConcurrentMap`, a `Hashtable`, or a `Collections.synchronizedMap`
wrapper over a `HashMap`, a `TreeMap` in natural order, an `EnumMap`, a `Hashtable` or a
`LinkedHashMap` in insertion order, each of the exact class (#2103; the wrapper's backing map and a
`LinkedHashMap`'s order are fields of `java.util`, which `collections=true` opens). On a
`Hashtable` and a `synchronizedMap` wrapper the read before a removal is taken under the map's own
monitor, with the removal. A map class of your own, an access-ordered `LinkedHashMap` (it reorders
on `get`), a `LinkedHashMap` whose order cannot be read, and a cache's `asMap()` view are not
followed. On those maps, a `get`, `putIfAbsent` or `computeIfAbsent` that returns a collection
notes it for the calling thread, an add to that collection is numbered before it stores (`add`,
`List.add(int, E)`, a queue's `offer`, `put` and `add`, a deque's `offerFirst`, `offerLast`,
`addFirst`, `addLast`, `putFirst`, `putLast` and `push`, a `Stack`'s `push`, and `addAll`,
which numbers its first element, #2102), and a
conditional `remove(key, value)` whose value is a collection is numbered and then reads the live
entry, so the removal makes one `get` the code did not. When the removal succeeds, a member still in
the unlinked collection is reported when its adder added it after the removal began, read the
collection back afterwards under the same map and key, and the compared value does not hold it:
netty-socketio's `join` against a `leave` that drops the room with
`remove(room, Collections.emptySet())` (`LostRoomMemberWeavingTest`, whose twin reads the room back
after the removal and retries). A member added before the removal began would have made the
comparison fail, so an older mark, or a collection swapped in under the key between the read and the
removal, counts nothing. The same rule drops an add numbered just before the removal began but stored
after the map compared: a real loss, missed on purpose (#2104, accepted; 2 of 18 losses measured
over three runs of the netty-socketio probe), since letting such adds count brought back 120 to 239
false members per run. A map class outside the JDK and a cache's `asMap()` view stay unfollowed
(#2103, accepted): the read before a removal could reorder, refresh or create an entry there, which
would change the program under test, and no real case of either has been met. Not followed either: a
collection read under a second map or key, `List.addAll(int, c)`, and a `remove(key)` without a
value. A thread's `addAll` counts as one add of its first element, so of a batch lost whole one
member is reported. A JDK queue or deque other than `LinkedList` compares by identity, so the only
removal of one that succeeds is `remove(key, liveQueue)`, which discards on purpose and is not
counted, unless the removing thread found that queue empty through a woven `isEmpty()` called on
`Queue`, `Deque` or a queue class, after its last read of the entry, in the same round, and with
no `poll` or `peek` that returned an element and no add of its own since (#2115): the
`isEmpty()`-then-`remove(key, sameQueue)` idiom meant to drop an empty queue, so each member added
after the check is counted as if the removal had compared with an empty one, and only when it is
still in the queue at analysis, so a drainer that runs what is left in the queue it dropped loses
nothing. Not seen as an emptiness check: `size() == 0`, `poll() == null`, `peek() == null`, and
`isEmpty()` called on `Collection`, a set or a list; with those the removal counts nothing. A join that never reads the collection
back is reported at analysis instead (#2101), as a member lost unless rechecked at `MEDIUM`, when
its thread never added under the same key again after the add. A join that finds its collection
gone and retries adds again, through a `get`, `putIfAbsent` or `computeIfAbsent` that returns
the new collection, and stays silent; a thread that only reads the key again, as a leave does, is
still reported. So is a retry that adds to a collection the hooks do not follow, such as one built
and added to inside `compute`, and a later add of any member under the key counts as a retry. A map
that orders its keys with a comparator is not judged this way, since `equals` does not say which
keys it holds as one. Up to 4,096 collections, held weakly, 256 threads per collection, 4,096 keys,
4,096 live adders per key and 4,096 unread members are followed per run. A finding names how many
collections went unfollowed past that, and an unread-member finding how many members; adders and
keys past their cap are dropped without a count.

A work-in-progress drain is followed when both options are on (#1950): `fields=true` weaves the
`AtomicInteger` add forms (`incrementAndGet`, `getAndIncrement`, `decrementAndGet`,
`getAndDecrement`, `addAndGet`, `getAndAdd`). On a counter one of those already gates, its swaps
and updates count too (#2105): a `compareAndSet`, `weakCompareAndSet*` or `compareAndExchange*`
that landed moves it from `expected` to `update`, `getAndSet` from the value it returned, and
`getAndUpdate`, `updateAndGet` and the accumulate forms from the value they replaced, so a drain
that takes its work off through a `compareAndSet` loop or `updateAndGet` is judged. A swap opens
no gate and is not remembered for the schedule after it: swaps are how a state machine (NEW,
SCHEDULED, RUNNING, DONE), a flag, a spin lock or a one-shot guard moves, none of which owes a
drain, so a counter moved only by swaps is not followed. A failed swap, and one that stores the
value it found, moves nothing. And `collections=true` weaves `Executor.execute`,
both `ExecutorService.submit(Runnable)` forms and `ScheduledExecutorService.schedule(Runnable, ...)`
(#2105). A `schedule` with a positive delay gates nothing: the drain waits out its delay on no
stack, which reads as a lost one. It, and a `Callable` submit or schedule, a periodic schedule,
`runAsync`, `supplyAsync`, every `*Async` stage method (`thenApplyAsync`, `whenCompleteAsync` and
the rest, on a `CompletableFuture` or another `CompletionStage`), `invokeAll` and `invokeAny`,
answer the add before them once the call returned, without opening, judging or withdrawing any
gate. A call that throws answers nothing, so a fallback `execute` in its catch is still gated,
except that an `invokeAll` or `invokeAny` throwing an `ExecutionException`, `TimeoutException` or
`InterruptedException` had accepted its tasks (some may have been cancelled unrun) and answers it,
and an `invokeAll` of no tasks, or a timed one whose timeout had already elapsed on
`AbstractExecutorService`'s own `invokeAll`, or on `newSingleThreadExecutor()`, which delegates to
one (`ForkJoinPool`, the virtual-thread executor and other delegating wrappers count as handing
every task over first), accepted none and answers nothing.
A stage method whose executor rejects the task does not throw: the JDK completes the returned
stage exceptionally. A stage that comes back already failed by a `RejectedExecutionException` is
treated as a call that threw, so the add stays for a fallback `execute` (#2154). Two other calls
read the same: a stage task that itself failed with that exception before the call returned, and a
stage whose upstream had already failed with it and that ends failed with it (`thenApply`,
`thenAccept`, `thenRun`, `thenCompose` and the either-forms fail it without calling the executor;
`whenComplete`, `handle`, `exceptionally`, `exceptionallyCompose` and the both-forms hand it to
the executor first). A delayed
`schedule` the scheduler accepted is the drain re-arming itself when its task is the very object a
gate drains, or is declared in the drain's class (a fresh lambda, method reference or task object)
and the scheduling thread took from that gate with no add to a gated counter, gated schedule or
other delayed schedule since; that gate is not judged stalled until the delay, at most 10 minutes, and the 2 s have passed. Another drain of the
same class, a sibling, stays judged, and a re-arm the scheduler refuses defers nothing. A delayed task
of the drain's class scheduled after a take, with neither between, is taken for a re-arm. So is one
scheduled from inside a pass of the drain, taken or not, after a gated hand-off or a timeout of
another class (#2148). The pass knows its gate only on the JDK's own executors: a task the woven
`execute` or `submit(Runnable)` wraps carries it (`ForkJoinPool`, `ScheduledThreadPoolExecutor`,
the virtual-thread executor, a `ThreadPoolExecutor` inside a run, and `Executors` wrappers of
them), and on a scheduler whose tasks are wrapped (the `Executor.execute` paragraph below says which), directly or behind `Executors` wrappers, an
immediate `schedule` and every re-arm carry it to the pass they start; a hand-off that opens no
gate of its own (a timer handing the drain to a pool, a re-trigger while the counter is above 0)
passes the running pass's gate on. No other executor, a Netty event loop for one, is handed a
wrapper, so a pass there cannot say which gate it runs for: a delayed task of the drain's class,
scheduled outside any pass that can, counts as the re-arm of each drain of that class such an executor
was given (#2156). Such a deferral ends 2 s after the gate's last
take or add from 0, since a timeout or heartbeat of the drain's own class cannot be told from a
re-arm: an abandoned drain beside one is reported 4 s after its last take instead of 2 s. A drain
whose passes kept re-arming it, twice or more since its last take or add from 0, each re-arm made
once the earliest one before it was half way due (so the timers one pass schedules, in any order,
are one re-arm, and a delay under 1 ms never counts), the latest due past that 2 s and no more than 2 s before the
analysis, is reported in a list of its own, "kept re-arming itself without taking", at `MEDIUM`
rather than as a lost wake-up: a correct drain backing off for longer than 2 s with nothing taken
and an abandoned drain beside a heartbeat of its class leave the same calls (#2148). A single long
re-arm, several timers one pass schedules at once, a drain that backed off and then gave up (once
its last re-arm is 2 s past due; a last pass that scheduled a timer of its class far out keeps it
`MEDIUM` until that timer is due, at most 10 minutes), and schedules made outside any pass on an executor that cannot name the pass are still an abandoned
drain. On those executors a pass's take window ends with the pass (a pass run
inline inside another puts back the outer pass's window, or keeps its own take when both run for
one gate), so a later task of the drain's class on the same pool thread is no re-arm; a take
outside such a pass keeps its window until the thread's next add to a gated counter, gated schedule
or delayed schedule, or the next such pass it runs at top level, which starts with no window.
An add that finds a counter at 0, followed on the same thread by an `execute`, a `submit(Runnable)`
or an immediate `schedule` with no other counter add between them, marks the counter as that task's gate; from then on every add to it is noted, from
any thread, so a Netty event loop started before the run still counts. The schedule is noted before
the call, since a task the executor runs inline takes before the call returns, and a refused
schedule withdraws its gate. `MISSED_SIGNAL` reports the counter when a run's threads added to it
and, at analysis, it is above 0, nothing has taken from it and no add has found it at 0 for 2 s,
and no thread's stack is inside the task (`AbandonedDrainWeavingTest`, whose twin reschedules on
acknowledgement). The first take must be made inside the task, and the same task scheduled again
after an add that found the counter above 0 makes it a count of tasks in flight; either way the
counter is no gate. A counter class that extends `AtomicInteger` (RxJava's `BasicIntQueueDisposable`, for example) is
followed too (#2105): the weaver resolves a call's owner through the type pool and substitutes the
`final` forms it inherits; `intValue` and `longValue`, which a subclass may override, stay as they
are (`AbandonedDrainSubclassWeavingTest`). RxJava schedules its drains with `Worker.schedule`, which
is not followed, so its own operators still draw no finding. A `volatile int` field an
`AtomicIntegerFieldUpdater` moves is a counter too (#2105), the way Reactor's operators and
hand-rolled drains keep `WIP`: the object and the updater together are the counter, so two
counter fields of one object are two counters, and the updater's add, swap and update forms count
as an `AtomicInteger`'s do (`AbandonedDrainSwapWeavingTest`). An `AtomicLong` and a `volatile long`
field an `AtomicLongFieldUpdater` moves are counters the same way, with the same add, swap and
update forms (#2105); a gate reads a `long` count clamped to the `int` range, which decides
nothing it judges (whether work is still counted) and caps only the count a finding prints. The
plain `weakCompareAndSet` of both (deprecated on `AtomicLong`) is woven too, its hook releasing
nothing, so a drain taking through it is judged, and a class that extends `AtomicLong` is followed
like one that extends `AtomicInteger`, through the `final` forms it inherits
(`AbandonedDrainLongSubclassWeavingTest`). Through such a subclass every store and arithmetic
update makes no check-then-act claim: `if (get() == 0) set(1)` on `this` is not judged as one. A Reactive Streams demand counter kept in a `long` (`requested`) that
schedules its emitter on the request that finds 0 and is lowered as items go out has the same shape:
a source that ends with demand left leaves it above 0, which may be reported as a drain that stopped
with work counted, the family of #2157 (not measured on a real library). Reactor's own schedulers (parallel,
single, boundedElastic, `fromExecutorService`, and `fromExecutor` given an `ExecutorService`)
hand work over through `submit(Callable)` and `schedule(Callable)`, which open no gate, so its
operators on them still draw no finding; only `Schedulers.fromExecutor` given an `Executor` that
is not an `ExecutorService` reaches `execute`. There, an operator that completes or is cancelled
returns from its drain without taking its counter back to 0 (`publishOn` does), which reads as a
drain that stopped with work counted and may be reported 2 s after its last take (#2157, read from
bytecode; a probe on Reactor 3.9.0 drew no finding). Each woven
thread remembers the counter of its last add until its next add or schedule, so an idle pool
thread keeps that object (for a field counter, the whole object that holds the field) reachable
until then: a test asserting that such an object is collected can fail only with the agent. A reference count that starts a task on its first acquire
(`if (refs.getAndIncrement() == 0) executor.execute(this::start)`) and is released by a
`compareAndSet` loop in the same class reads as a drain once the release runs inside the task's
class, and is reported if it rests above 0 for 2 s; the same code released with
`decrementAndGet` already was. A `set` on a gated counter and its ordered forms (`lazySet`, `setPlain`, `setOpaque`,
`setRelease`, and an updater's `set` and `lazySet`) count like a swap from the value the hook reads
just before the store: a plain read on the atomics, and on the updaters a volatile `get` the
happens-before model does not record. An add that lands between that read and the store makes the
take look smaller, never a take an add. A direct write to a `volatile` field an updater moves
(`this.wip = 0`) counts the same way, once an add through that updater has found the field at 0:
the field is matched by name to the updater whose add last found it at 0, on an object of the
field's declaring class. Not followed: a
counter that only swaps move (a `compareAndSet` loop on the producer side too), a `Callable` or a
scheduler outside the JDK's interfaces
(RxJava's `Worker.schedule`), and an add that finds 0 on
one thread whose schedule is made by another (#2105). These stay, accepted: a swap on a counter
cannot be told from a swap on a state machine, a flag, a spin lock or a one-shot guard, none of which
owes a drain, so following swap-only counters would judge those too;
a disposed RxJava worker drops its task without throwing, so a correctly cancelled drain would read
as abandoned until a finished drain can be told from an abandoned one (#2157); and no real case of
an add and its schedule on different threads has been met. A stall shorter than 2 s at analysis is not
reported.
Up to 64 counters are followed at once, held weakly; past that the one with the oldest add from 0,
take or creation is let go, and a counter let go is not judged.

A woven store of `0` or `1` to an `int`-shaped `volatile` field (`int`, `boolean`, `byte`,
`short`, `char`), and a woven read of one that returns `0` or `1`, also go to `MISSED_SIGNAL` for
the lost stop (#2046): `TelemetryRegistry.volatileStore` and `volatileLoad` pass them on, and the
detector keeps only a field declared `boolean` (looked up once per class and field, since the JVM
stores a `boolean` as an `int`; a field whose lookup fails, a type missing at run time among them,
is no flag). A set records the setter and its clock; a clear by another thread, before any thread
but the setter read the flag `true` and with no happens-before from the set, is a candidate, which
the clearing thread confirms by reading the flag back `false` twice, or, on a field named like a
stop, once in a method it is still running when the round ends (its stack is read then, on the
runner thread, and matched against the frame above the library's hooks that made the read, #2261).
A later set by any thread, or a read of `true` by the clearing thread, cancels it. Confirmed
candidates are reported when the round ends or at analysis (`LostStopWeavingTest`,
`LostStopBlockedWeavingTest`; the twins in `LostStopKeptWeavingTest` leave the flag alone, or start
the clearing loop only after the stop). A field named like a running loop is followed the other way
round too (#2262): a `false` stored by a stop-named method while the flag is not set, by a thread that
knew of the loop's launch (its woven `Thread.start` or submission), and then the loop's own `true`
with nothing ordering the two, which the loop confirms by reading `true` in the method that stored it
or one that method calls (`LostStopRunningFlagWeavingTest`). Such a store walks the stack once to find the method. Until any thread of the JVM has set a followed flag, a store of
`0` and every read return after one volatile read; after that, each pays the lookup of the
calling thread's run. Both threads must belong to the run: a thread started from code the agent
does not weave is not followed (with `collections=true` the woven `Thread.start` attributes it),
and a read of `true` by a thread outside the run does not count as seen. Each round follows the
flags of its first 1,024 objects; a set on a further object is not followed.

A queue has the same shape (#1249): `if (!queue.isEmpty()) queue.remove()` on a
`ConcurrentLinkedQueue` or a `BlockingQueue` throws `NoSuchElementException` when another consumer
takes the last element between the two, and with elements to spare it takes one the check never
saw. A woven `isEmpty` that answered no, or a `peek`, notes the head; for `isEmpty` that means a
`peek` the code did not make, so it is made only on a JDK queue, and another `BlockingQueue`'s
`isEmpty` notes nothing, since its `peek` may throw (tomcat-jdbc's `FairBlockingQueue` documents it
as unsupported) or have effects
([#1598](https://github.com/PIsberg/async-test-lib/issues/1598)). The thread's next `remove()`
or `element()` on that queue in the same round, or a `poll()` whose result the call site
dereferences without testing it for `null` (`queue.poll().run()`, #1278), is reported by `BlockingQueueDetector` when it
returned a different element, or threw, and the noted head is gone from the queue, so another
thread took it in between. A head still in the queue was passed by an insertion ahead of it (a
priority queue, a `push`), which leaves the check true, and stays silent. A `poll` or `take` after
the check is the safe form and consumes it. Graded `PROMPT`, like the map's keyless pair; under the
queue's own monitor it stays silent (`CheckThenActWeavingEndToEndTest`). A plain `ArrayDeque` is
not judged here, since the shared-collection detectors report it whatever the pair.

Blocking calls are classified by thread too (#991, #993). Every woven blocking call (a sleep, a
`join` or `get` of a pending future, a latch await, a take) also reaches
`BlockingOnNonBlockingThreadDetector`, which reports it on a thread that must not block: a Reactor
`NonBlocking` scheduler thread, a Netty or Vert.x event loop, or a Kotlin `Dispatchers.Default`
worker. Those threads are started inside the framework, so the run claims one only when the
framework's own code is woven: add its scheduler packages to `includes=`
(`reactor.core.scheduler`, `io.netty.util.concurrent`, `io.vertx.core`, `kotlinx.coroutines`), and the
woven start or submission inside it carries the run to the thread
(`BlockingOnNonBlockingThreadWeavingTest`, `BlockingOnNonBlockingThreadSparesTest`).

Pooled tasks carry two more feeds (#995). The task wrapper a woven `submit` hands the pool snapshots
the MDC at the task's start and end for `MdcContextLeakDetector`, and gives the task an id, so the
woven `ThreadLocal.get`, `set` and `remove` can tell `ThreadLocalMonitor` which task set a value: a
task that reads a value an earlier task on its thread set and left behind is reported, if two tasks
on that thread both set it, which a set-once per-thread cache never does
(`ThreadLocalTaskLeakWeavingTest`, `ThreadLocalTaskLeakSparesRemovalTest`,
`ThreadLocalTaskLeakSparesCacheTest`, `MdcTaskLeakWeavingTest`, `MdcTaskLeakSparesClearedTest`).

Persistence handles are watched by name (#992). A JPA `EntityManager` or Hibernate `Session` is not on
the agent's class path and must not be, so `PersistenceHandleWeaver` substitutes nothing: before a
call whose owner, as written at the call site, is `jakarta.persistence.EntityManager`,
`javax.persistence.EntityManager`, `org.hibernate.Session` or `org.hibernate.StatelessSession`, it
copies the receiver off the stack and hands it to `JdbcConnectionSharedDetector`, which reports a
handle two threads held at once; a `close()` lets it go. Calls with more than two arguments, or a
`long` or `double` one, are left alone (`PersistenceHandleWeavingTest`,
`PersistenceHandleSparesOnePerThreadTest`).

A lock its owner releases on close is credited (#1986). Chronicle Map's query context releases its
write lock in its own `close()` and nothing calls `unlock()`, so `LockOwnerCloseWeaver` hands the
receiver of each `close()` whose call-site owner is outside the JDK, or is `AutoCloseable` or
`Closeable`, to `LockLeakDetector`. That ends the closing thread's holds of each lock whose class
is declared in the closed object's class or a superclass, and an `unlock()` that follows counts as
the same release (`LockOwnerCloseWeavingTest`, `LockOwnerCloseWeaverTest`). It is the innermost
weaver, so the poll and store analyses never see its call (`UncheckedPollWeavingEndToEndTest`).
The limits, each a leak missed and never one invented:
- The match is by class, not instance. A thread holding two such contexts' locks and closing one is
  credited both, and a hold leaked in one body execution is ended by a close in a later one.
- The close must be a direct `close()` call in woven code; one made by unwoven code (a framework's
  close, a method reference) is not seen. The close of a user subclass of `ExecutorService`,
  `ZipFile` or `RandomAccessFile` (and on JDK 25 and later `Deflater` or `Inflater`), which
  another table substitutes, is credited by that table's hook, by the receiver's runtime class, also
  through a method reference such as `pool::close` (#2250).
- A JDK lock (`java.*`), a `ReentrantLock` or subclass (analysis asks it directly), and a
  top-level, local or anonymous lock class are never released this way.

The same close ends the hold in `HeldLocks`, the lockset every race verdict reads, and in
`LockOrderValidator` (#2097), by the same class match, and also when the lock, or the
`ReadWriteLock` behind a view, is the object closed (`LockOwnerCloseLocksetWeavingTest`). A
`ReentrantReadWriteLock` is exempt like a `ReentrantLock`, and a monitor is never dropped. For
these two the limits cut both ways:
- A close that ends a hold too early, one that did not release the lock, the outer of two
  same-class contexts, or the body of `close()` itself, which still holds the lock when the hook
  runs before it, makes an access under the lock read as unguarded: a race can be reported on
  guarded code, and a hand-off published under the lock is not credited. In `LockOrderValidator`
  a hold dropped early is a missed inversion, never an invented one.
- A close the agent does not see, the limits listed above, keeps the hold: on this thread every
  later access looks guarded by a lock nobody holds, which hides a race, the direction this
  library otherwise never takes.

Kotlin's `runBlocking` is watched by name as well (#1007). Kotlin compiles `runBlocking { }` to a
static call on `kotlinx.coroutines.BuildersKt`, named `runBlockingK` or `runBlockingK$default` by
kotlinx 1.11 and `runBlocking` or `runBlocking$default` by older releases, and none of those types
may be on the agent's class path. So `RunBlockingWeaver` inserts one call of a hook that takes and
leaves nothing before each such call, in every woven class outside kotlinx itself, and
`BlockingOnNonBlockingThreadDetector` reports it on a coroutine dispatcher worker of either
dispatcher, on a thread that must not block, and on any thread whose stack holds a
`kotlinx.coroutines` frame below the call, which is how a `runBlocking` nested in another, or one
on an executor dispatcher's plain thread, is seen without a thread class to classify
(`KotlinRunBlockingInsideACoroutineIsReportedTest`); that thread must still be the run's, which
the woven `execute` makes it on a bare JDK pool and through the
`Executors.unconfigurableExecutorService` wrapper `newSingleThreadContext` adds (#1107). Both the calling code's package and
`kotlinx.coroutines` belong in `includes=`: the first so the call site is woven, the second so the
dispatcher worker is attributed to the run (`RunBlockingWeavingTest`, `RunBlockingSparesTheCallerTest`,
and with real kotlinx `consumer-fixture-langs/kotlin`).

A Kotlin coroutine `Mutex` is watched by name and descriptor too (#1007). An inlined
`withLock(owner) { }` compiles to `INVOKEINTERFACE kotlinx/coroutines/sync/Mutex.lock` and
`unlock`, and a bare `lock()`, `unlock()` or `tryLock()` to the interface's static `$default`
bridge. `KotlinMutexWeaver` replaces each of the six with a static hook that takes the same stack,
its Kotlin types written as `Object`, and makes the original call through a handle bound to the
receiver's own kotlinx; a descriptor from some other kotlinx is left alone. A lock called without
an owner is made with a fresh owner token of the agent's, which kotlinx compares by identity and
so treats exactly as no owner. The lock hook reads the calling coroutine's `Job` from the
continuation, and `KotlinMutexReentrancyDetector` keeps it with the token. A `tryLock` takes no
continuation, so before its hook the weaver loads the one of the function the call is made in:
`this` in a suspend lambda's `invokeSuspend`, the trailing `Continuation` parameter of a suspend
function, or `null` elsewhere, and a mutex the `tryLock` takes is kept with that `Job` the same way
(#1220). `select { mutex.onLock { } }` takes the mutex inside kotlinx, but `select` is inline, so
each clause is registered in the caller with `INVOKEINTERFACE kotlinx/coroutines/selects/SelectBuilder.invoke`.
The two registrations of a `SelectClause2`, with and without an owner, are replaced by hooks that
also take the enclosing continuation, loaded as for `tryLock`. A clause whose `clauseObject` is a
`Mutex` is registered with the agent's owner token where it had none, and the token is kept with
the caller's `Job`; it holds the mutex only if the clause wins, which `holdsLock` answers. Every
other clause is registered unchanged (#1220). It reports a lock that
waits while the mutex's own `holdsLock` says a token of the caller, or of a coroutine suspended for
the caller's scope, holds it. The mutex answers, so an unlock outside `includes=` ends a hold like
any other (#1221); a lock outside `includes=` holds no token, and a reentry under it is missed
(`KotlinMutexReentrancyIsReportedTest` and its silent twin, with real kotlinx, in
`consumer-fixture-langs/kotlin`).

Executors are watched the same way. The fourteen `Executors` factories are woven, and an executor a
run thread creates through one of them is declared to `ExecutorShutdownDetector` as the run's own,
which is the detector's whole rule: an executor handed in from outside the run, or built in a
static initializer, is never declared, so leaving it running is not reported (#387). A
`submit`, or a one-shot `schedule` (#1281), whose future the caller never kept is seen as the
`POP` after the call, and `FutureIgnoredDetector` reports that future when its task failed, because
nothing can ever read the exception it holds; a scheduled task still pending at analysis draws
nothing. A woven `scheduleAtFixedRate` or `scheduleWithFixedDelay` hands its
future to the same detector whether the caller keeps it or not, since dropping a periodic task's
future is normal: it is reported when the task threw, which ends the schedule for good, unless a
woven `get` threw that failure into the body (#1254). A `supplyAsync` or `runAsync` whose future the caller drops is handed to
`CompletableFutureExceptionDetector` the same way. The stage functions the agent already wraps
for the happens-before model mark a callback's entry and exit, so a woven `join` or `get` of a
future that is not done, or a sleep, latch await, `Object.wait` or take from an empty queue, is
reported when it happens inside a callback, and the same calls inside a task on the common
`ForkJoinPool` are reported as blocking that pool.

Child processes are watched too. A woven `ProcessBuilder.start` or `startPipeline` records each
child with its builder, which is how a stderr merged into stdout is told from a pipe on Linux,
where the JDK still hands out a pipe object for it. A woven `Process.waitFor`, timed, with a
`Duration` (JDK 25+) or neither, records which of the
child's stdout and stderr are still pipes no thread has taken, and the woven `getInputStream`,
`getErrorStream`, `inputReader` and `errorReader` record a take on whichever thread makes it.
`ProcessStreamStarvationDetector` reports a wait whose pipe no other thread took: a child that
writes a pipe's worth blocks, and the wait never returns. A drain thread or task that takes the
pipe after the wait began excuses it (`ProcessFeedSparesCorrectUseTest`). One that runs in code
the agent does not weave, a process library's own pump threads for example, takes its pipe
unseen, and the wait is reported with a hint to add that library to `includes=` (#996). The same
detector hears the woven `PipedOutputStream.write` and `PipedInputStream.read` calls and reports
one thread on both ends of a pair, paired through the writer's private `sink`; a write through a
variable typed `OutputStream` is not woven (#994).

The same option substitutes `Object.wait`, `notify` and `notifyAll` (#694), which is what feeds
`MissedSignalDetector` without a recorded call: the hooks run with the monitor held, so a notify is
judged against the threads really inside `wait()`. The weaver also inserts one call in front of
the backward jump that closes a loop around a woven wait, and a wait whose thread reaches it
after waking is a `while (!ready)` loop's and is never reported. A wait with no such jump around it
is an `if`'s.

The whole class is read before any of it is emitted, so the wait may sit in a helper the loop calls
(#707); a helper in another class is recognised whether it is inherited from a supertype or reached
through an interface, which the call site names instead of the class that waits (#709).

Which of the two classes is woven first used to decide it, and load-time weaving delivers the
unhelpful order almost every time: a class named only inside a method body is resolved lazily, on
first execution of the instruction naming it, so when the caller is woven at load its helper has
not been loaded at all. Measured on one pair of fixtures in one JVM before the fix, caller first
gave 0 marks where helpers first gave 1. Since #715 a call the weaver cannot resolve is remembered
against the signature it named, and a later class registering that signature has the callers
retransformed, which runs the weaver over them again with the helper now in the index.

A helper a class inherits and calls under its own name is a third case (#1607): commons-pool2's
`GenericObjectPool.create` calls `BaseGenericObjectPool.wait(Object, Duration)`, and the bytecode
names `GenericObjectPool` as the owner. Such a call is resolved through the class's supertypes like
any other, and a method that waits only through it counts as waiting for the loops around it. The
order cannot be left to a retransformation here: the JVM loads a superclass while it defines the
subclass, so the subclass is always woven first, and its loop would run unmarked until the
retransformation landed. The weaver therefore reads the declaring
superclass's class file through the woven class's loader, as Byte Buddy's own type pool does inside
a transform, and registers its waiting methods before it weaves the subclass. Only the
superclass's own waits and its calls to them count; platform and library types are never read.

The window is narrowed, not closed. The retransformation is handed to a daemon thread rather than
run inside the transform that triggers it, because a transform runs while a class is being defined
and calling back into `retransformClasses` from there re-enters the transformer chain under the
defining thread's locks. A loop that executes before the retransformation lands still runs unmarked
code, and a finding recorded in that window is still a finding. It is one of the readings keeping
`MISSED_SIGNAL` at `PROMPT`.

A jump counts as closing the loop when it is an unconditional `goto` and something is read
between the loop's head and the wait, which is how javac and kotlinc close a `while`.
`do { wait(); } while (!ready)` closes with the predicate test itself,
and a loop closed by `continue` reads nothing before it blocks; both enter `wait` before they have
read the predicate, and both are reported. A `do`/`while` behind an entry guard on its own
predicate is the exception (#1605): `if (ready) return; do { wait(); } while (!ready);`, which is
cache2k's `Entry.waitForProcessing`, and `if (!ready) { do { wait(); } while (!ready); }` read the
predicate before the first wait. The weaver recognises the conditional jump right in front of the
loop's head: one that lands on the loop, through straight-line code only, on the same condition
the back-edge repeats it on, with a return or throw on the way that falls through it, or one that
jumps past the whole loop on the opposite condition. The opcodes stand in for the predicate, so an
`if` that falls into the loop either way, and a guard on another condition, still leave the wait
reported.

A guarded loop may also be closed by a different test (#1725):
`if (done) return; for (;;) { wait(t); if (done) return; if (late()) return; }`, which is Apache MINA
SSHD's `DefaultSshFuture.await0`. The deadline closes that loop, so its back-edge says nothing about
`done`. The weaver marks it when a test in front of the loop and a test after the wait read the same
field or argument-less call and leave on the same answer. It refuses the mark when a thread can reach
the wait past either test, when the loop holds two waits, or when a lock is taken after the guard.
A call counts as taking a lock when its name starts with `lock`, `tryLock` or `acquire`.

Two ways out of a correct loop never reach its back-edge, and neither is reported (#1501). A
`wait` or `await` that ends in `InterruptedException` was cancelled, not woken, so it is dropped
unjudged. And a timed `Condition.await(time, unit)` or `awaitUntil(deadline)` whose `false` the
caller tests at once, `while (!done) { if (!ready.await(..)) return; }`, is confirmed as the loop's
at that test: the weaver puts `conditionAwaitResultTested` in front of the `IFNE` right after the
call, whose fall-through is the caller's own code for the timeout. `if (!done) ready.await(..);`
pops the result instead and is still reported. `Object.wait(timeout)` returns nothing to test, but
the deadline check written after it, `while (!done) { monitor.wait(t); if (late()) return; }`, is
the loop's back-edge: javac compiles that last `if` to a conditional jump straight back to the head,
and such a jump marks the loop when the loop's own exit test stands before the wait, which a
`do`/`while` never has (#1551). The back-edge call goes in front of that jump, so it runs on the
way out too. A deadline test followed by more of the body, `if (late()) return; work();`, leaves by
the `return` past the `goto` that closes the loop, so a wait a marked loop encloses also confirms
itself as it returns: a dry replay of the buffered method finds which waits a marked back-edge
encloses, and the emitting replay puts a `loopWaitReturned()` call right after each (#1555). A method
that awaits a `Condition` gets the dry replay too (#1732); a loop around a helper that awaits still
gets no mark. The back-edge marks themselves are unchanged, and a library without that hook is woven without the
call. The same dry replay settles each loop once, at its last jump back, and every jump back to that
head gets the same answer (#1733). Judged at the first of two, a `continue` before the rest of the
body, a test after the wait that jumped forward to code still inside the loop looked like one that
leaves it, so `for (;;) { wait(t); if (!done) { if (more) continue; } work(); }`, which waits again
after `done` is set, was taken for a correct loop. A notify that found no waiter counts against an
agent-observed wait only in the round it was made in.

A compiler that rotates loops emits `goto test; body; test: if (...) goto body`, so its `while`
closes with a conditional jump and puts the test after the wait. That shape counts too, when the
loop head is entered by a `goto` that lands between the wait and the back-edge, which is what a
rotated loop has and a `do`/`while` has not (#710). ECJ rotates and javac does not, so without this
a correct poll compiled by Eclipse would be reported; `MissedSignalRotatedLoopWeavingTest` compiles
the shapes with the real ECJ and reads the marks back. kotlinc emits the javac shape for both
`while` and `do`/`while`, first checked by hand at 2.4.10 and gated since #714 by a pair in
`consumer-fixture-langs/kotlin`: a Kotlin `while` poll that must stay silent and a Kotlin
`do`/`while` that must be reported, run against the agent with `-javaagent`. The gate lives there
rather than beside the ECJ one because a mark-level gate would need a Kotlin compiler on
`async-test-agent`'s test classpath, and the language toolchains are deliberately confined to that
fixture's own pom. It asserts on the finding instead of on the marks, which is what a user sees;
the firing half is what stops the silent half passing by nothing being woven at all.

**What the hold costs.** Reading the whole class before emitting any of it means holding every
method of every class `collections=true` weaves, including the great majority that never call
`wait`, as a tape of replayable actions (#711). Measured against the streaming tables, which emit
each method as it arrives: one monitor-table pass over six ASM and Byte Buddy classes, 119,871
class-file bytes, allocates 3,218,824 bytes against 1,648,720, a ratio of 1.95x, and takes 13-14 ms
against 9-11 ms on JDK 26 and 9 ms against 8 ms on JDK 21. That is roughly 13 extra bytes of
short-lived garbage per class-file byte and roughly 3 ms extra per 100 kB of bytecode, paid once
per class while the agent attaches and never inside a round.
`MonitorWeavingAllocationBudgetTest` holds the ratio at 2.2x, so a change in the shape of the hold
fails a build instead of being absorbed.

Holding the methods in ASM's own encoding instead, a scratch `ClassWriter` written as they arrive
and read back through a `ClassReader` at the end, was built and measured on the same classes at
2.14x: the second reader rebuilds the whole constant pool as strings, which costs more than the
captured lambdas it saves. It is not in the tree, and the measurement is recorded here so the same
afternoon is not spent twice.

**Ordering the lockset cannot see (1.12.3).** The same hooks feed the shared happens-before model,
`HappensBefore`, which `RaceConditionDetector` and `AtomicityValidator` consult before they report
a round: a round whose every conflicting pair the model orders is not reported. The detectors on
the shared per-instance round verdict (`SelfGuard`, the `Shared*` family among them) consult it
too: a thread whose use of the instance the model orders after the previous thread's takes it
over rather than sharing it, while two threads using it at once still report. For the field
stream the accessing thread's clock is stamped at publish time and travels through the ring with
the event, since the drain thread's own clock orders nothing. The edges are the ones the Java memory
model names for the woven calls: an element offered to and taken from a `java.util.concurrent` queue
(or any `BlockingQueue` or `ConcurrentMap`, and the synchronized wrappers), where an offer the queue
refused publishes nothing, and a `BlockingQueue.drainTo` takes each element it moved, into a
`List` (#1295) or any other collection (#1294), a value put into and read back from such a map
(with `put`, `replace`, `putAll` or `Properties.setProperty`, #2095),
an element added to such a collection with `add`, `addAll` or `List.set` and read back with
`List.get`, `Queue.peek` or `element`, `Deque.peekFirst` or `peekLast`, or a for-each, `forEach`
or `stream()` over it, or handed to the predicate of a `removeIf` or the function of a `replaceAll`, whose result is
published in turn (#2298), a value stored with `putIfAbsent` and one read with `getOrDefault` or
`Map.forEach`, and a value a `compute`, `computeIfAbsent`, `computeIfPresent` or `merge` stored,
received by the caller it is returned to (#1294; a refused `add` or `putIfAbsent` publishes
nothing), the key and value of each entry a for-each, `forEach` or `stream()` over `entrySet()`
hands out, and of the entry a `NavigableMap` `firstEntry`, `lastEntry`, `floorEntry`,
`ceilingEntry`, `lowerEntry`, `higherEntry`, `pollFirstEntry` or `pollLastEntry` returns,
an element read with `Vector.elementAt`, `firstElement` or `lastElement`, pushed on a `Stack` and
read with `peek` or `pop`, read with `getFirst` or `getLast` on a `Deque` or a `List`, with
`SortedSet.first` or `last` or a `NavigableSet` `floor`, `ceiling`, `lower`, `higher`, `pollFirst`
or `pollLast`, through `Deque.descendingIterator` or a `listIterator()` in either direction, out
of `toArray`, out of a copy a `java.util` constructor or a `copyOf` made (#2374), or as a `parallelStream()` reaches it, a value read through the `elements()`
enumeration of a `ConcurrentHashMap` or `Hashtable`, what a `ConcurrentHashMap` `search`,
`searchValues`, `searchKeys`, `searchEntries`, `reduce`, `reduceValues`, `reduceKeys` or
`reduceEntries` returns (#1375; the primitive `reduce*To*` forms return no object to receive),
the keys and values a threshold `forEach`, `forEachKey`, `forEachValue` or `forEachEntry` hands
its action or transformer, an object put into such a map as the key and read back through
`keySet()`, `keys()` or an entry (a `String`, a boxed number or an enum constant is not published
as a key, since unrelated code shares it),
the same key or element found by a `containsKey` or `contains` that answered `true` (an equal one in a `ConcurrentHashMap`,
its `keySet()` or a `ConcurrentHashMap.newKeySet()`, whose refused `add` finds the earlier one too; elsewhere the very
object, unless it is such a shared constant),
`CountDownLatch.countDown` and an `await` that reached zero or a `getCount` that read it, `Semaphore.release` and an acquire that
took a permit (`acquire`, `tryAcquire`, `acquireUninterruptibly`, or a `drainPermits` that took at
least one, #1501), a `CyclicBarrier.await` and the normal returns from the same generation (#1246; the
generation is read under the barrier's own lock, which needs `collections=true`), with the
barrier action ordered after every party's arrival and before every return (#1267), the end of each task a woven `submit` or `execute` wrapped
and an `ExecutorService.awaitTermination` or `isTerminated` (#2278) that returned `true` or a `close` that returned, once the
executor reports itself terminated (#1266; the common pool never does, so its `close` orders
nothing), the first `shutdown`, `shutdownNow` or `close` of an executor and any of these three, an `isShutdown` or `isTerminating` that returned `true`, a
later one of the same calls, a task the executor refused by throwing because it was shut down (one that it discards says nothing), a stage of a `CompletableFuture` that failed since the executor of its `*Async` call refused it for that (#2294), the `rejectedExecution` it was refused by, or an `isCancelled` that found a periodic or delayed task
cancelled by it or by a `set...AfterShutdownPolicy(false)` after it (#2290, #2294; two threads that both shut it down first, at the same moment, count both, and a `ForkJoinPool` subclass's own `shutdown` orders nobody by what it did
before its super call; what a `ThreadPoolExecutor` subclass does in its own `close` before the `super.close()`, between its own `shutdown` and `super.shutdownNow()`, and in its `terminated()` does count, for whoever finds it ended, and so does a `super.isShutdown()` or a sister of it that asks; the rest that is missed is in #2294), the first `shutdownNow` of one that another thread had shut down before and whatever says that it has ended or found such a task cancelled
(but no `isShutdown`, which was so already), a `Phaser` `arrive`, `arriveAndDeregister` or `arriveAndAwaitAdvance` and every return
from waiting for that phase to advance, through `arriveAndAwaitAdvance`, `awaitAdvance` or either
`awaitAdvanceInterruptibly`, or from a `getPhase` or `isTerminated` that found it advanced (#1265; keyed by the root phaser, whose phase a tiered phaser's
children share; a phaser forced to terminate mid-phase orders nothing, while one that terminates
as a phase completes, its last party deregistering or `onAdvance` returning `true`, still orders
that phase, #1499), and `Thread.start` and a `Thread.join` that returned with the thread finished (every
`join` overload is substituted for this), an `isAlive` that answered `false` or a `getState` that answered
`TERMINATED`, and what interrupts a thread (`Thread.interrupt`, a `ThreadGroup.interrupt`, a `cancel(true)` that is in time for the task it runs, from JDK 22 on also of a `ForkJoinPool`'s, a `shutdownNow` of its pool, or a `close` of it by a thread that is interrupted before or while it waits there, and what an `invokeAny` or a timed `invokeAll` had seen when it gives a task up, or who interrupted the caller of one) and whoever finds
it interrupted, the thread itself in a woven catch or finally that gets the `InterruptedException`, or any thread by an `interrupted` or `isInterrupted` that said
yes. What a `Thread` subclass's own `interrupt()` or a `FutureTask` subclass's own `cancel` does before its super call counts, when the agent wove it (#2301). A stage function on a pool's thread, and a task that a `CallerRunsPolicy` runs there, are interrupted by a stop of that pool. A stage of a class of the program's own, and an `interrupt()` or `cancel` override in a class the agent did not weave, are not followed. `size()`, `isEmpty()`, `availablePermits()`, `isLocked()` and a pool's `getCompletedTaskCount()` order
nothing: they name no element that was handed over, and most are documented as estimates or for monitoring. Since #741 also: a `CompletableFuture` completed with
`complete`, `completeExceptionally` or an `obtrude` call and a `join` or `get` that observed it, where a
`complete` the future refused publishes nothing; a task handed to `ExecutorService.submit` or
`CompletableFuture.supplyAsync`/`runAsync`, which starts ordered after the call and is ordered before
a `get` or `join` of its future on any thread (#2278), as is one handed to `schedule`,
`completeAsync` or an `ExecutorCompletionService`, whose `take` and `poll`, and those of the queue the code gave it, order their caller after the task whose
future they return (after every task of the service that has ended when they return it before the submit that made it is back); the
tasks of an `invokeAll`, which its caller comes after, and of an `invokeAny`, whose caller comes after the
one it returned the value of, not after one still running (#2290). A `RecursiveTask`, `RecursiveAction` or `CountedCompleter` of a woven class, one with
an `exec()` of its own there, and one that woven code made with `ForkJoinTask.adapt` or `adaptInterruptible` (#2293) starts
ordered after the thread that forked or invoked it or gave it to a `ForkJoinPool`, as does whoever takes it out of a queue with `pollTask`, `pollNextLocalTask`,
`pollSubmission` or `drainTasksTo` (a `tryUnfork` orders nobody), and is ordered before whoever finds it done: a `join`,
`get`, `invoke`, `invokeAll` or `quietlyJoin` that returned, an `isDone`, `isCompletedNormally` or `isCompletedAbnormally` that said yes, and, for every
task of a pool that one of its threads ran, a `helpQuiesce` or an `awaitQuiescence` or `isQuiescent` that said yes. A `CountedCompleter` is done when nothing is
pending, and not when its `compute()` returns: whoever counts one down (`tryComplete`, `propagateCompletion`, `firstComplete`, `nextComplete`,
`complete` or a lowered pending count) comes before the `onCompletion` that finds nothing pending and before whoever finds the topmost task done, and a
part that the count leaves out, or that is still at it after a `quietlyCompleteRoot`, before nobody (#2293). A pool counts its own
threads only: a task that a thread from outside ran, as it helped the common pool or in an `invokeAll`, may still be under way, so two test
threads that both fork into the common pool and wait for it to be quiescent can race. One that was cancelled while it ran orders nobody, and a `complete` orders the
reader after the thread that called it (#2290). Each run of a `scheduleAtFixedRate` or `scheduleWithFixedDelay` task
starts ordered after the call and the run before it. Whoever saw the pool terminated comes after every run, and a `get` that threw
because a run failed comes after that one; a cancel waits for no run and orders nobody after one, except the one a pool makes itself
when it is shut down, after the last run. `invokeAny` does not say whose value that is: of two tasks that returned
the same object, `null` or a constant, both count. The tasks that failed before count on a `ThreadPoolExecutor`, which looks at each,
not on a `ForkJoinPool` or a virtual-thread executor. So does each side of an
`Exchanger.exchange`, ordered before its partner's return. A `FutureTask` of the program's own is ordered before a woven `get` of it on any
thread, whether a woven class calls its `run()` itself, the Memoizer idiom, or hands it to `execute`, `submit`, `schedule`,
`runAsync` or `thenRun` (#1307). What a `done()` of a woven class does is not: the JDK lets the `get` return before that runs. Nor is what a woven
subclass does after its `super.run()`, `set(...)` or `setException(...)`, or a `runAndReset()` that failed, or a `Thread` subclass after the `super.run()` that ran the task (#2299), unless two
threads were in the task at once. Any thread may settle a task by `set` or `setException`, and comes before the `get`; one that finds it settled orders nobody. In a class that is not woven
the agent sees the end of the run, not the moment the task was done: what the thread does in the rest of `run()`, or in an unwoven `done()`,
counts as part of the run when that ends within 100 ms of the `get`, and else the `get` orders nothing. A task run through `Executors.callable(task)` or
`new FutureTask<>(task, value)` orders its reader too, and one the JDK runs for a call in code that is not woven orders its reader after nothing. A
`Future.isDone()` that answered `true` orders its caller as a returned `get` would, and one that
answered `false` orders nothing. `isCancelled()`, `isCompletedExceptionally()`, `state()`, `resultNow()`,
`exceptionNow()` and `getNow` order their caller too when they found the future done. A future that a `cancel`, an `orTimeout` or a `complete` made done while its task
still ran orders nobody after that task, and neither does an `allOf`, an `anyOf`, a `copy` or a composed stage
finished that way (#2288). After a `completeOnTimeout` or a `completeAsync` the same goes for a task's own future, and for one made of
others if somebody looked at it while the work behind it still ran, since the value does not say where it came
from. A future made done by a `complete` or a `cancel` orders its reader after the thread that called it, so a task
that cancels its own future is seen. That holds for a function that runs inside the `complete` too, unless the value is `null`, a
boxed primitive or an enum constant, or the work behind the future had ended by then: the work may have given it the same one just
before, so the function is then ordered after both. Of two threads that cancel a `CompletableFuture` at the same moment both count, as the JDK tells both that
they did it. A `complete`, `completeExceptionally` or `cancel` that the future refused, since it was done, orders its caller as an
`isDone()` that answered `true` does. A stage whose function was never called, an `exceptionally` after a success or a
`thenApply` after a failure, orders its reader after the stage before it, except in the `Either` forms. A future class with an `isDone` or `isCancelled` of its own is not
asked how it came to be done, and orders its reader after the task either way; a `join` of a `CompletableFuture.copy()` observes the future
copied, as does one of what `toCompletableFuture()` makes of a minimal stage and a stage registered on a
`minimalCompletionStage()`, and a `join` of an `anyOf` observes the children that are done when it returns. The submitted task runs wrapped, which only
the JDK's own executors get, also behind an `Executors.unconfigurable*` wrapper, since only there nothing a caller can reach returns the task. A get on
a thread that did not submit it finds the same, unless eight later ones that are still in use took its place in a table of 4,096 times eight, and
except for what a `complete` released to a future behind it that nobody holds any more.
A function registered on a `CompletableFuture` with `thenApply`, `thenAccept`, `thenRun`,
`thenCombine`, `thenAcceptBoth`, `runAfterBoth`, `thenCompose`, `whenComplete`, `handle`,
`exceptionally` or `exceptionallyCompose`, or their `Async` forms, runs wrapped as well: the thread
that runs it is ordered after the registering thread and after the completion of each stage it
waits for, and a `join` or `get` of the stage it returned, on any thread, is ordered
after it. A `thenCompose` or `exceptionallyCompose` stage completes when the stage its function
returned does, so its join, and a stage registered on it, is also ordered after what a woven
`complete` of that stage released and after the task or stage behind it, when the function's own
thread submitted or registered that one (a `supplyAsync` inside the function, say) and it was not done when the
function returned it; of one done by then, only what was known of it at that moment counts.
The `Either` forms carry only the registering thread's clock, since which stage they followed is
not known. A call typed against `CompletionStage` is woven too, and wraps the function
only when the stage is a `CompletableFuture`: any other implementation gets the caller's own
function, since it might hand it back. A `CompletableFuture` never does, so the wrapper cannot be
seen.
`Executor.execute` runs its task wrapped, ordered after the call, on the JDK executors that never
hand a task back: `ForkJoinPool`, `ScheduledThreadPoolExecutor` and the virtual-thread-per-task
executor, matched by exact class (#741), a `ScheduledThreadPoolExecutor` of a class of your own, and an `Executors.unconfigurableExecutorService` or
`unconfigurableScheduledExecutorService` wrapper a woven call made, judged by the executor it
forwards to (#1107), as is a wrapper an `Executors` factory builds inside the JDK, such as the one
`newSingleThreadExecutor` returns, whose executor is read from the JDK's own field, which needs
`collections=true` (#1269). A `ThreadPoolExecutor` hands its tasks back from `getQueue`, `shutdownNow`
and `remove` and passes them to `beforeExecute`, `afterExecute` and its rejection handler, so it is
wrapped for only inside a run (#1155), where the woven forms of those three calls give back and find
the caller's own task. `PoolTaskWeaver` rewrites a subclass's `beforeExecute` and `afterExecute`, and
a handler class's `rejectedExecution`, to be handed that task too: it inserts a call at the method's
entry that stores the task the wrapper holds back into the parameter, and tells the library which
classes it rewrote (#1173). A handler written as a lambda, or as a reference to a method of the class
that makes it which nothing can override, is handed that task the same way (#1238). A subclass's own
`execute`, `remove` and `shutdownNow` are handed and given the caller's tasks, since the wrapping and
unwrapping happen at their super calls, which the agent rewrites (#1238). A task such an `execute` puts
into the pool's queue itself once the pool refused it, as Dubbo's eager pool does, is wrapped there, and
so is one a woven rejection handler puts back (#2229).
A pool is wrapped for only if
its queue is, or extends, one of the JDK's first-in-first-out queues: a `PriorityBlockingQueue` compares
its tasks, so it is given the caller's own (#2227). A handler that refers to another class's method or
to one a subclass can override, an override or handler outside `includes=`, and an executor outside
the JDK are not wrapped for, and give no edge (#1238). A scheduler queues futures of its own, so a `ScheduledThreadPoolExecutor` subclass hands a task
to none of its methods but those by which it is given one and `decorateTask`. It is wrapped for, by `execute`, `submit`
and every `schedule` form, unless it declares one of the first. `PoolTaskWeaver` has a `decorateTask` handed the
caller's task, as it does a `beforeExecute`, and one outside `includes=` leaves the scheduler unwrapped. From JDK 25 on
a `ForkJoinPool` is a scheduler too, and the exact class is wrapped for (#2294). With `fields=true`, a volatile write releases that field
of its object, and a read of the same field acquires at the read what the write whose value it
returned published: reading one volatile field receives nothing a write of another published, and
a read that returned an older value receives nothing the later write published (#742). The acquire
goes into the reading thread's clock, so everything the thread does after the read is ordered,
including its accesses to the object the read returned, which is how a node published through a
volatile `next` reaches its reader (#804). A field is the one its class declares, whatever static type
the access went through, so a subclass field that shadows a superclass field has a clock of its own,
and a volatile write in a constructor releases once the super constructor has run (#813). An `AtomicReference` is modelled the same way (#741): a
`set`, `lazySet`, `setRelease`, successful `compareAndSet` or `getAndSet` releases the slot, and a
`get` or `getAcquire` acquires what the store whose value it returned published, so the same object
read out of another slot receives nothing. Its `updateAndGet`, `getAndUpdate`, `accumulateAndGet`,
`getAndAccumulate`, `compareAndExchange` and `weakCompareAndSetVolatile` run as that `get` and that
`compareAndSet` (#1334), so an object built in an update function is published to the thread that reads
it through the slot; `weakCompareAndSetPlain`, the deprecated `weakCompareAndSet` are
not woven and order nothing. The acquire and release flavours of the exchange and the weak swap order
the side they name (#1336): a won release swap publishes what it stored and acquires nothing, and an
acquire swap acquires what the store of the reference it read published, won or lost, and publishes nothing. So is a reference slot reached through an `AtomicReferenceFieldUpdater`,
an `AtomicReferenceArray` element or a `VarHandle` (since #741): their volatile, release and successful
compare-and-set stores release the slot, and an updater `get`, an array `get` or `getAcquire`, or a
handle's `getVolatile` or `getAcquire` acquires. Since 1.14.4 (#1336) an array element's `updateAndGet`, `getAndUpdate`, `accumulateAndGet`, `getAndAccumulate`, `compareAndExchange` and `weakCompareAndSetVolatile`, and an updater's four update and accumulate forms, run as that `get` and that `compareAndSet`, as the `AtomicReference` ones do; so do a reference `VarHandle`'s `compareAndExchange` and `weakCompareAndSet` on an instance field, a static field or an array element. The acquire and release flavours on an array element and on a handle order the side they name, as the `AtomicReference` ones do; `weakCompareAndSetPlain` is not woven and orders nothing. An `AtomicStampedReference` is a slot too (#817): its
`set` and successful swaps release, its `get`, `getReference` and `getStamp` acquire. An `AtomicMarkableReference` is one on the same terms, with `isMarked`. An `AtomicBoolean`, `AtomicInteger` or `AtomicLong` used as a completion flag or counter is modelled the same way (#1315): `set`, `getAndSet`, `compareAndSet` and the increment, decrement and add forms release the atomic, and a `get` acquires what the store whose value it returned published, so a field written before `done.set(true)` is ordered before a read made after `done.get()` returned `true`, and one written after the `set` is not. A `compareAndSet` that loses publishes nothing. Won or lost, it has read the value it found, so the thread that made it comes after the store of that value, as after a `get`; that goes for every atomic, updater, handle and array element here, and for a reference, stamped or markable slot. A `compareAndSet` from 0 or `false` to 1 or `true` of an `AtomicInteger`, an `AtomicBoolean` or an `int` instance field is the exception: it is how a spinlock is taken, so the lockset judges it and it orders nobody after the thread that held the lock before, however that one let go of it: with a store of 0, a swap back or a decrement. Everybody who takes the lock does come after whoever last opened it, which is what any other store of a 0 is: one by a thread that did not hold the lock, one over a number other than the holder's 1 (a slot made with a -1 or a 1, a gate closed with a -1 or a 2, a counter of several threads, a state machine), or the holder's own once another thread has counted on from its 1. A holder on whose 1 another thread counts, or that stores a 2 or more itself, holds no lock by it any more, and comes after the store of the 0 it swapped from then on: the owner of a drain loop, whose counter others raise while it works. The same goes for a flag the lockset no longer takes for a lock, a one-shot flag or a thread's oldest beyond sixteen (#2063). A swap from 0 to 1 that loses comes after the store of the number it found, unless that is the 1 by which another thread took the lock. A thread that loses to such a 1 and then goes on without the lock comes, from its next access on, after what the other one had done before it took the lock, though not after what earlier holders did: the second of two threads that each bring a half and leave it to the second to put them together ([#2292](https://github.com/PIsberg/async-test-lib/issues/2292)). One that takes the lock first comes after nobody. A flag taken by a `getAndSet(true)` that returned `false` is held too, but its taker comes after whoever stored that `false`, so a race around such a lock is not reported either. A thread that asks `get() == 0` before it swaps comes after whoever stored that 0, as after any `get`, so a race around a lock taken that way is not reported ([#2292](https://github.com/PIsberg/async-test-lib/issues/2292), with the correct locks, gates and barriers that still are). Of any other slot, an `AtomicLong`, a `boolean` field, a static field or an array element, no lockset knows the lock, so such a swap orders like the rest. A method reference to one of these methods (`flag::get`, `slot::set`) counts as the call, except a serializable one and one to a method of a `VarHandle`. A swap that lost through a `VarHandle` orders its caller only where the agent can read the slot as the swap does: not through a handle that converts what it reads (`MethodHandles.filterValue`). A handle on a field of a hidden class, or on JDK 21 and 25 on an inherited field, cannot say which field it reaches and orders nobody. On a later JDK one on an inherited field that was looked up in the subclass orders those who use a handle looked up there too, not one looked up in the class that declares the field, nor a direct access to it. One with its receiver bound orders whoever wins or reads through that same handle, not a direct access to the field. Since 1.14.4 (#1317) `lazySet`, `setRelease`, the update and accumulate forms of an `AtomicInteger`, and a won `compareAndExchange`, `compareAndExchangeRelease`, `weakCompareAndSetVolatile` or `weakCompareAndSetRelease` release too, and the previous value a `getAndSet` returns and the witness of a `compareAndExchange` or `compareAndExchangeAcquire` acquire. That holds whatever the code does with the answer of a `VarHandle` call: use it, drop it, or take it as an `Object` or a wider number. The object a `getAndSet` took out of a slot belongs to the thread that got it, unless the code drops the answer: whoever only replaces an object has not been handed it. Such a step comes after the store of the number it starts from as far as those are concerned who read what it stored: threads that move the number on and back while the step is under way are before it too. The value an increment, add, update or accumulate returns acquires nothing, so a counter every thread bumps does not order the bodies by who happened to bump first; read it with `get` to order after what it published. There are three exceptions. A raise from zero comes after whoever lowered the counter, since only one thread at a time finds the zero: the caller that raises the work-in-progress counter of a drain loop, and has what the loop touches until it lowers the counter to zero again ([#1952](https://github.com/PIsberg/async-test-lib/issues/1952)). It comes after whoever stored that zero as well, `if (busy.getAndIncrement() == 0) { ...; busy.set(0); }`, where the counter has been raised from zero before, but not after those that only raised it meanwhile. An increment, an add and an update function (`updateAndGet`) all count, on an array element too ([#2292](https://github.com/PIsberg/async-test-lib/issues/2292)). Another is a permit: `if (permits.decrementAndGet() >= 0)`, or `getAndDecrement() > 0`, or the opposite of either, where a decrement that found none is taken back. Whoever got one comes after everybody who stepped on the counter before, as after the `release` of a `Semaphore`, once somebody has raised it. A budget that nobody gives back orders nobody, and two that have a permit at once are still judged against each other. The sign has to be asked for in the method that made the step, against 0, on an `AtomicInteger`, an `AtomicLong` or a field updater ([#2292](https://github.com/PIsberg/async-test-lib/issues/2292)). The last is a countdown: a counter that was set, or armed for each round by a swap from 0 (`pending.compareAndSet(0, parties)`), and otherwise only ever lowered, whose step to zero acquires what the earlier steps published, since the last of N comes after the other N - 1 in every schedule (1.17.0, [#1445](https://github.com/PIsberg/async-test-lib/issues/1445)). So does the last release of a reference count, a counter raised from 1 (the first `retain`) before any release left something of it, and never raised from zero ([#2266](https://github.com/PIsberg/async-test-lib/issues/2266)). So does counting up to N: whoever finds the value an `incrementAndGet`, `getAndIncrement`, `addAndGet` or `getAndAdd` returned equal to the number it is compared with (`done.incrementAndGet() == parties`, or `>=` for what an `incrementAndGet` or `addAndGet` returned), on a counter nobody ever lowered, acquires what the earlier steps published. A limit check (`> max`, or `getAndIncrement() >= max`) orders nobody. Any other counter that is raised, by an increment or a swap, is a gauge and orders nothing at zero. Six limits: a permit count that starts full looks like a countdown until its first permit comes back, so in that one schedule the taker of the last permit is ordered after the earlier takers; a gauge that a swap raises from 0 to 2 or more looks like a countdown until a step raises it from something else; a gauge that starts at 1 and is raised first, a pool's size, looks like a reference count until it is raised from zero; a counter that more than N parties raise orders whoever comes Nth after the N - 1 that happened to come first, or after a later one that lost a race for an earlier value; a method that calls itself between a count and its comparison, on another counter that returns the same number, takes the one for the other; and some true counts still order nothing: one compared in a `switch`, with a `c ? a : b`, through a second local or in another method, compared after the thread counted something else or after arithmetic on it (`getAndIncrement() + 1 == n`), made through a method reference, or set back with a `compareAndSet`, as well as a reference count that starts above 1 or is released before its first `retain`. The permit, the countdown and the counts cover `AtomicInteger`, `AtomicLong` and their field updaters, not array elements. For an `int` or `long` field that a `VarHandle` reaches it covers the raise from zero, by a `getAndAdd`, a bitwise update or a swap, the countdown and the reference count (#2292), but not counting up to N; the acquire and release forms do the half they name, except that a static field's acquire form takes nothing. `getAcquire` on all three, and `intValue` and `longValue` on an `AtomicInteger` or `AtomicLong`, acquire like `get` (#1317). An `AtomicLong`'s `getAndSet`, `compareAndExchange` and its acquire and release flavours, acquire and release weak swaps, and update and accumulate forms are modelled as an `AtomicInteger`'s: each releases what it stores (the release flavours and a won swap only), and a returned previous value or witness acquires (the acquire flavour and the volatile forms only). An `AtomicIntegerFieldUpdater` is modelled the same way under its field's own name, so its stores release and its `get` acquires, and an updater store and a direct volatile read of the same field (or the other way round) order each other; an updater whose field cannot be resolved orders nothing (#1317). An `AtomicLongFieldUpdater` is modelled the same way, and so is a `VarHandle` of an instance field, a static field or an array element that holds a number, a `char` or a `boolean`, or one boxed: its volatile and release stores and won swaps release, its `getVolatile`, `getAcquire` and the previous value or witness of its volatile and acquire swaps acquire, and its add and bitwise updates run as a releasing compare-and-set loop. A store through it and a direct volatile read of the same field order each other, or the other way round, except for a static field that holds its number boxed. A `getAndSetAcquire` or `getAndSetRelease` orders the side it names, of a reference or a boxed number too ([#2296](https://github.com/PIsberg/async-test-lib/issues/2296)). A spinlock is an `int` instance field only. A number in a `byte[]` or a `ByteBuffer`, reached through a `byteArrayViewVarHandle` or a `byteBufferViewVarHandle`, is a slot of its own by the byte it starts at, as an array element is by its index. Two buffers over the same array share their slots. Two over the same memory outside the heap, a `duplicate()` or a `slice()` of a direct buffer, do not, since neither says where that memory is, so go through the same buffer object on both sides ([#2296](https://github.com/PIsberg/async-test-lib/issues/2296)). A handle of a `MemorySegment` orders nobody, nor does a number's handle that converts what it reads or was given its receiver beforehand. An `AtomicIntegerArray` or `AtomicLongArray` element is a slot of its own, modelled as an `AtomicInteger` is, so a store to one element publishes nothing to a read of another. The plain and opaque forms, `weakCompareAndSetPlain`, `getPlain` and `getOpaque` order nothing (#1317). The slot is the field the updater or handle reaches,
the same clock a direct access to that field uses, or the element's index. A plain or opaque access
orders nothing, and an updater's field is named only while `java.util.concurrent.atomic` is open to the
library, which `fields=true` arranges. The value is compared as a primitive's bits or a
reference's identity, held weakly by the release so the model keeps nothing alive, and among the
field's last four writes only (up to 48 for a reference slot that is swapped, or a number whose reader once came too late for the write it read; a reader later than that comes after the oldest write that is kept), since a write is released just before it is stored and a read can
still return an earlier value while later writers are in that window (#813). An `ArrayDeque` or a `HashMap` promises nothing and gives no edge. A lock
hand-off is deliberately not an edge: the lockset judges locking, and ordering it by the one
schedule a run took would hide what another schedule exposes.

Three limits worth knowing before switching it on:

- **Guarding works, and has to.** Monitor weaving is installed alongside, so a collection touched
  only inside a `synchronized` block reports nothing even though the test never declared the lock.
  Lock weaving rides along too: a `Lock.lock()`/`unlock()` call site in woven code feeds the same
  lockset, `ReadWriteLock.readLock()`/`writeLock()` call sites resolve each view to its owner,
  in shared mode for the read side, as do a `StampedLock`'s `asReadLock()`, `asWriteLock()` and
  `asReadWriteLock()` views. A `ReentrantReadWriteLock` view handed out before the attach or by
  unwoven code keeps its mode, and resolves to the lock whose internal `Sync` it shares (#1498). And `StampedLock`'s own call shapes are modelled the same way
  (write stamps exclusive, read stamps shared), so a collection guarded by a `ReentrantLock`, a
  `ReentrantReadWriteLock` or a `StampedLock` reports nothing either. An optimistic read holds
  nothing, so `tryOptimisticRead()` and `validate(long)` mark where a speculation starts and
  whether it held: the field reads in between count as reads under the lock in shared mode when
  `validate` returned `true`, are dropped when it returned `false`, since the caller discards what
  it read, unless the caller threw the answer away (`lock.validate(stamp);` as a statement, a call
  followed by a `POP`), when they count as plain reads (#823). Converting an optimistic stamp
  with `tryConvertToWriteLock`, `tryConvertToReadLock` or `tryConvertToOptimisticRead` answers
  the speculation the same way: a conversion succeeds only while the stamp still validates, so a
  success counts as a `validate` that held and a failure as one that did not (#1498). The reads
  count as plain reads when
  nothing validated them before the thread's next
  speculation on the same lock, its next write to a field it read in the speculation, or the end
  of the round (#740). A write to an object the speculation has not read, such as copying the
  fields into a result holder before `validate`, leaves it open (#1498). A speculation on
  a second lock nests inside the first instead of closing it, and reads it validates are judged
  by the enclosing one's `validate` as well (#823). A lock acquired only inside unwoven
  code still needs `AsyncTestContext.holdingLock(...)`. The same monitor entry also tells
  `SynchronizedNonFinalDetector` which instance the monitor of a `synchronized (owner.field)` block
  was read from (#793): javac compiles it to a load of the owner into a local, a read of the field
  and the entry, and the weaver reloads the owner from that local, so a lock that one instance
  reassigns is reported with no recording call, and a non-final lock per instance stays silent.
  This one entry is woven in every mode, the default mode included (#1976): there the field is named
  by the class the instruction names, which for an inherited field may be the subclass.
- **Waiting for a volatile field is not a check (with `fields=true`).** A ticket lock's
  `while (serving != ticket) Thread.onSpinWait();` reads old values on the way to its turn, and builds
  nothing on them. The weaver marks a volatile read in a loop that only looks (`WaitingReadAnalysis`:
  no store to a field or an array, no monitor, no call but `onSpinWait`, `yield`, `sleep`, `park`, the
  clock and the caller's own interrupt), and such reads do not make the later `serving = serving + 1` an
  unsafe compound access. So a ticket, a `turn` two threads hand each other and a flag one sets and the
  other clears are silent when each store comes after the one before it (#2292). Two threads that end
  their wait at the same value and both store, `while (busy); busy = true;`, are reported in the rounds
  where they do. A wait through a getter, or in a loop that also calls the program, is not marked, and
  such a field is still reported.
- **Asking whether a lock is one's own is not a check either (with `fields=true`).** A reentrant lock that
  keeps its owner in a plain field, as `AbstractQueuedSynchronizer` does, reads it without the lock:
  `if (owner == Thread.currentThread())`. Nothing another thread stores there makes that true, so the read
  may overlap any store, and the weaver marks it (#2292). It has to be a comparison with the call, or with a
  local that is given nothing but its answer. The stores among themselves still have to be ordered: two
  threads that both find the owner is somebody else and both store themselves are reported. So is the
  question when another thread stores the one who asks, as a lock that is handed on does without order. A
  comparison with a parameter, with a thread id, or of a value kept in a local first is not marked.
- **Spinlocks and hand-offs are exclusion too (with `fields=true`).** A won
  `VarHandle.compareAndSet(this, 0, 1)` on an `int` field is a spinlock: the weaver replaces the
  call with a hook that performs it and declares a lock on that receiver's flag, released by a
  `compareAndSet(this, 1, 0)`, an `int` `set` through the handle, or a plain write to the field by
  the holder. A volatile field replaced only while it is held is safe publication, which is how
  Caffeine's `StripedBuffer` table reads now (#554). The same holds for an
  `AtomicIntegerFieldUpdater` bound by a `newUpdater` call the weaver saw (`compareAndSet`,
  released by the swap back, `set`, `lazySet` or the holder's write), and for an `AtomicBoolean` or
  `AtomicInteger` that is the lock itself (`compareAndSet(false, true)`, `!getAndSet(true)`,
  `compareAndSet(0, 1)`, released by the swap back, `set` or `lazySet`). The value-returning
  releases are substituted too (#658): `getAndSet`, `getAndAdd`, `compareAndExchange` and the weak
  swaps on the handle, `getAndSet`, `getAndAdd`, `addAndGet`, `getAndDecrement`, `decrementAndGet`
  and `weakCompareAndSet` on the updater and the `AtomicInteger`, and `compareAndExchange` and the
  weak swaps on both atomics. A handle bound before the agent attached is resolved from its own
  descriptor (#558), and an updater bound before it from its own target class and field offset,
  which the agent opens `java.util.concurrent.atomic` to read (#659), to the module of the library
  copy each woven loader resolves and to nothing else (#668). In every mode the agent also opens
  `java.util.concurrent.locks` to that module, so `ReentrantLockDetector` and `LockLeakDetector` read
  a held lock's owner thread at analysis instead of the name the lock prints (#855).
  A spinlock is never trusted past what its flag says: it counts as held only while the flag
  still reads locked and this thread is its last observed winner, re-checked whenever the lockset
  is read. A release through a call the weaver does not substitute (`Unsafe`, JNI, reflection, a
  reference to a `VarHandle` method, unwoven code) therefore drops the lock before the
  next access is recorded instead of leaving it declared, which would make every later write on
  that thread look guarded. A flag field swapped from 0 to 1 32 times with no release of it ever
  observed is a one-shot state flag, a `subscribed` or `initialized` marker, and not a spinlock:
  its swaps declare nothing from then on, and the holds already declared drop at the next re-check
  (#2056). An `AtomicBoolean` or `AtomicInteger` lock is pooled under one key, so it is judged per
  thread instead: a thread holding more than 16 of them at once has its oldest hold taken for a
  one-shot flag and dropped from its lockset (#2063). One narrow window survives for those forms: a release landing between
  another thread's check of the flag and its swap leaves the old holder passing that re-check until
  the new holder records itself (#658; the forms are listed in `SpinLocks`). A thread's lockset keeps at most 64 holds (nested
  locks, re-entries and holds whose release was never seen); an acquisition past that is not
  recorded, so accesses under it look unguarded. The run then logs
  `runner.telemetry.lockset-overflow` at INFO with how many acquisitions were dropped, and an
  atomicity report with findings ends with a "Caveat" line giving the count (#2065). Separately, the
  object a reference `getAndSet` returns, or a `Queue.poll` or JCTools `MessagePassingQueue`
  `poll`/`relaxedPoll` hands back, is reported as taken. So is the object a commons-pool2
  `GenericObjectPool.borrowObject()` lends, or a timed `borrowObject(Duration)` or `borrowObject(long)`
  (#2058), or a `GenericKeyedObjectPool` lends under a key in the same three forms (its `Duration`
  one from commons-pool2 2.13.0), or a `SoftReferenceObjectPool` lends untimed (#2121), including a
  shaded copy that keeps the `pool2.impl` package tail, Tomcat's repackaged
  `org.apache.tomcat.dbcp.pool2.impl` copy among them (#2140), a subclass's own `super` call and a
  call site typed by a subclass that does not declare the method itself (#2121), and a call typed by
  the `ObjectPool` or `KeyedObjectPool` interface or by `BaseObjectPool`, the way commons-dbcp2's
  `PoolingDataSource` and `PoolableConnection` and Tomcat's copies of them borrow and return
  (#2121). Those calls may reach any implementation, so their hooks record the hand-off only when
  the pool's class at run time is one of the three pools, or a subclass declaring neither
  `borrowObject` nor `returnObject`. A borrow typed by a pool class that runs a woven override of
  `borrowObject` hands the object over only when that override makes a borrow of its own, a `super` call
  or a method reference it creates itself for instance, or when the pool itself made a loan meanwhile and has the object on
  loan, so a borrow a helper class outside `includes=` makes from the same pool counts too: an override
  that lends by itself hands nothing over, and races through it are reported (1.17.0, #2209, #2217). An
  object the pool lent before the override was entered, one kept ready by an earlier call for instance, is
  not a loan this call made, so a correct pool of that kind may be reported; so is one whose helper borrows
  from another pool. The pool is taken to have made the loan when its count of loans moved and its table
  cannot be read, and a `SoftReferenceObjectPool`, which keeps no count, when the object is on loan at all.
  An override outside `includes=` is taken to pass the call on, so a race through
  one that does not stays hidden. What a pool factory does to the object inside `returnObject` on
  the returning thread, a `passivateObject` resetting it or a `validateObject` reading it, is part
  of the hand-off (#2141): a field or array element access, or a call on a collection, a
  `StringBuilder` or another shared instance the agent follows (#2208), made in that callback, called directly by the
  `returnObject` the woven call site just released the object to, is released again with the
  object, as the pool's idle deque orders it before the next borrow. Work the pool does after the
  object is idle again (a keyed pool's `reuseCapacity`), another pool's `returnObject` the agent
  did not see, and a write after `returnObject` has returned stay outside it and are still
  reported. An `activateObject` or `validateObject` that one of those pools calls inside `borrowObject`,
  on the borrowing thread, is part of the hand-off too, in every mode (#2208): the idle deque has
  already handed the object over, so the woven callback takes what its last owner published before
  its first access. The factory's class must be in `includes=`; a woven class written from an
  unwoven factory's callback, and a callback the evictor or other code calls, are not covered. Where
  the stack cannot say which return a
  callback belongs to, nothing is released and the finding stays: more than four returns nested in
  each other's callbacks, a return made again from the same instruction inside its own callback, an
  access more than 64 frames above the call site, a thread whose walk was cut at 64 frames (it
  marks no return until a walk reaches the bottom of its stack), and the rest of a callback that
  returned something to a pool overriding `borrowObject` or `returnObject` (#2208). These limits are accepted: each keeps a reported write in a factory callback that is in fact handed on, a false positive of the opt-in `fields=true` mode, but only for shapes no real pool has shown. Removing them means replacing the woven `returnObject` call with a hook that makes the call itself and pops its mark in a `finally`, a rework of the return marks to do once such a case is met. Its `returnObject` publishes what the returning
  thread did to the next borrower, through the pool's idle deque or its monitor (#1983). The queue
  and slot takes need `fields=true` or `collections=true`; the pool's two call sites are woven in
  every mode, the default mode included (#2057). A sub-interface of `ObjectPool` is not resolved, and an
  implementation of the interface that is none of the three pools records nothing (#2121). A queue that orders nothing itself, an
  unsynchronized `java.util` collection such as an `ArrayDeque`, does not count when the offer and the
  poll held no lock in common, a side with no lock sharing none: an unguarded deque, one guarded on
  one side only, and one guarded by two different locks hand nothing over (#751). A `synchronized`
  method's monitor counts, though no instruction takes it: the weaver hands it to the offer and take
  hooks (#796), and in any other instance method but a constructor it hands over `this`, which
  counts when held, so a `synchronized` method that polls through a private helper is seen too.
  The weaver also declares a `synchronized` method's monitor to the lockset at the method's entry
  and releases it before each return (#822), so a monitor held only by a `synchronized` method
  further up the stack counts where the queue call sits in another object's method, a static
  helper or a lambda body. An exception leaving the method passes no return; the entry is
  re-confirmed with `Thread.holdsLock` whenever the lockset is read and dropped once the monitor is
  let go. A
  take starts a new ownership generation, exclusive to the taker until another thread touches it, and
  locks only have to agree within a generation. That is netty's chunk moving between magazines
  (#555). Another thread's access inside the generation the receiver is still in withdraws the
  taker's exclusivity for that whole generation, including accesses the taker made before it, so
  an alias kept from before the take cannot hide behind the order its access was published in
  (#559). In a generation a later take closed, an access withdraws it only when its thread neither
  took that generation nor owned the one before it: the previous owner's late access is a hand-off,
  and when no access showed who owned generation 0, the thread that offered the object to the
  queue it was polled from is that owner, from the `collections=true` hooks for `Queue.offer`/`add`,
  `Collection.addAll` on a queue, `Deque.offerFirst`/`offerLast`/`addFirst`/`addLast`/`push`,
  `BlockingDeque.putFirst`/`putLast` and its timed `offerFirst`/`offerLast`
  ([#692](https://github.com/PIsberg/async-test-lib/issues/692))
  and `BlockingQueue.offer`/`put`, and from `fields=true` for a reference slot (`set`, `lazySet`,
  `setRelease` or `compareAndSet` on an `AtomicReference`, an `AtomicReferenceFieldUpdater`, an
  `AtomicReferenceArray` or a `VarHandle` (instance field, static field or array element)) and a
  JCTools `offer`/`relaxedOffer`.
  `BlockingQueue.take`, `Queue.remove()`, `remove(Object)` on a queue,
  `Deque.pollFirst`/`pollLast`/`removeFirst`/`removeLast`/`pop`, and `BlockingDeque.takeFirst`/
  `takeLast` with its timed `pollFirst`/`pollLast` are takes like `poll`, and `drainTo`
  and `removeIf` on a queue drop every offer recorded into it, so an element taken or drained and
  put back through an unwoven call cannot keep naming its first offerer
  ([#664](https://github.com/PIsberg/async-test-lib/issues/664),
  [#692](https://github.com/PIsberg/async-test-lib/issues/692)); a removal in unwoven code, or
  through an iterator, still can. Only when no such offer was recorded does every thread get that
  benefit: an element that entered through code outside `includes`
  ([#630](https://github.com/PIsberg/async-test-lib/issues/630)). Spinlock shapes not modelled,
  so writes under them still report: `Unsafe.compareAndSwapInt`, and an
  `AtomicIntegerFieldUpdater` created before the agent attached whose target cannot be read (a
  library copy in a loader outside the woven loader chains, a named module, or a JDK whose updater
  implementation changed shape).
- **Thread-safe types are skipped.** A receiver from `java.util.concurrent`, a
  `Collections.synchronizedX` wrapper, a `Hashtable` or a `Vector` synchronizes where nothing can
  be woven, so recording it would report every shared use. Those calls are delegated and never
  recorded. So is any receiver that inherits no instance state from a bootstrap-loaded class: its
  fields live in weavable code, where the field weaver already watches them, and a stateless
  implementation such as Guava's discarding queue has nothing a write could corrupt.
- **Threads are counted per round.** Rounds are ordered by the runner, so two accesses from
  different rounds cannot race; a collection written by one (virtual) thread per round is
  sequential, and a finding names the widest single round.
- **`super` calls keep their dispatch.** Only virtual and interface invocations are rewritten. A
  decorator's `super.get(...)` must stay an `INVOKESPECIAL`, or the substitution would re-dispatch
  virtually into the override and recurse.

**Named modules.** Woven code calls into the library, so a woven class in a named module has to
read the library's module. The JVM gives every transformed class a read edge to the unnamed module
of the agent's loader, which covers a library on the class path. For a library on a module path
(the automatic module `se.deversity.asynctest`) or in another loader, the agent adds the edge to
the copy the woven class's loader resolves, in every mode
([#862](https://github.com/PIsberg/async-test-lib/issues/862)). Before that fix only `fields=true`
added it, and the first woven call under `collections=true` or the default accessor weaving threw
`IllegalAccessError`.

**Robustness.** Parsing never throws (an exception in `premain` would abort JVM startup).
Whitespace is trimmed, empty entries are skipped, keys are matched **case-insensitively**,
and **unknown keys are ignored**. A `null` or blank argument leaves the default behavior
(instrument every non-ignored class) fully intact.

### 3.3 Runtime self-attach (no launch flag)

```java
import se.deversity.asynctest.agent.AsyncTestAgent;

@BeforeAll
static void attachAgent() {
    AsyncTestAgent.selfAttach("includes=com.myapp");
}
```

`selfAttach()` obtains an `Instrumentation` handle via Byte Buddy's
`byte-buddy-agent` (`ByteBuddyAgent.install()`) and installs the same transformer used by
`premain` — no `-javaagent:` launch-flag edit required. `selfAttach()` is equivalent to
`selfAttach(null)` (instrument everything not ignored).

**When to prefer it.** Use self-attach when you cannot control JVM launch flags (for example,
an IDE run configuration or a shared surefire setup), and want to scope instrumentation to a
single test class's `@BeforeAll`.

**Retransformation caveat (already-loaded classes).** Unlike `premain`, self-attach happens
*after* application classes may already be loaded. It therefore installs with
`RedefinitionStrategy.RETRANSFORMATION` + `disableClassFormatChanges()`. Because the injected
`@Advice` only inlines a method-entry prologue — it adds no fields, methods, or interfaces —
the class schema is unchanged and retransformation is safe. **Verified empirically**
(`SelfAttachTest`): accessors of classes loaded *before* the attach are re-woven in place,
exactly like classes loaded afterwards, and so are the classes the attach loads while it runs.

**A class the JVM refuses does not cost the others their weaving.** `retransformClasses` is
all-or-nothing per call, and some classes cannot be re-verified at all: Netty's optional logger
adapters fail with `InternalError: class redefinition failed: invalid class` when log4j is absent
from the classpath, because re-verifying them needs a type that is not there. Byte Buddy's default
passes every loaded class in one such call and its default listener swallows the failure, so a
single refused class used to leave the agent installed but weaving nothing that had already
loaded, silently. The agent therefore retransforms in fixed batches, halves a failing batch until
the refused class stands alone, and prints one line naming it:

```
[ASYNC-TEST-AGENT] Could not re-weave already-loaded class io.netty.util.internal.logging.Log4JLogger: java.lang.InternalError: class redefinition failed: invalid class
```

If detectors go quiet after an attach, that line is the first thing to look for. Pinned by
`RetransformBatchIsolationTest`; measured on a real classpath in
[the corpus eval](../analysis/corpus-eval.md#what-the-corpus-taught-the-model-in-five-rounds), where
the defect cost 874 of 1074 instrumented classes and the whole documented-unsafe detection column.

**The attach loads classes of its own, and those used to be lost.** There are three sets, not
two. Retransformation covers what is already loaded at the moment of the attach; load-time weaving
covers everything loaded afterwards; and in between sits a set nobody thinks about — the classes
the retransformation pass itself loads while it runs. Byte Buddy describes an already-loaded class
through the reflection API, and reflection eagerly resolves every field and method signature type,
so describing a class *loaded the types it names*. Those loads happened on the attaching thread while
Byte Buddy held its circularity lock, where the transformer declines without calling any listener,
and the default `DiscoveryStrategy.SinglePass` took its snapshot of the loaded classes before they
existed. Woven by nothing, with no error and no log line.

It was expensive and it looked like file order. The corpus eval measured it: running its two test
classes in the other order moved detection of documented-unsafe subjects from 20 of 20 to 6 of 20,
because the classes that went missing were the test class's own field types — `MutableInt` and
`MutableLong` were never consulted while 56 other `commons-lang3` types wove normally
([#316](https://github.com/PIsberg/async-test-lib/issues/316),
[#321](https://github.com/PIsberg/async-test-lib/issues/321)).

Two things close it. The agent discovers with `RedefinitionStrategy.DiscoveryStrategy.Reiterating`,
which re-queries the loaded set until it stops growing and so picks up whatever the pass loaded. And
`WovenFromBytes` has a loaded class read from the bytes the JVM hands over instead of by reflection,
which loads nothing. The second is what a class woven again after the attach needs (#715), since no
pass follows that one: the classes it named stayed unwoven for good. Pinned by
`SelfAttachTest.classLoadedByTheAttachItself_isStillWoven`, `ReweaveAfterAttachTest` and, for the startup
agent, `PremainReweaveTest`.

**And if a class is ever missed again, the agent says so.** The reason the above took an afternoon
to find is that there was no line to look for. After a dynamic attach the agent now diffs the type
names the transformer was handed against `getAllLoadedClasses()`, filtered by the same ignore and
`includes` matchers the install used, and names whatever is left:

```
[ASYNC-TEST-AGENT] 1 already-loaded class(es) were never handed to the transformer, so they are
woven by nothing and invisible to every agent-fed detector. ...
[ASYNC-TEST-AGENT]   com.example.probe.Payload
```

A healthy attach prints nothing. Pinned by `AttachCoverageReportTest`; `premain` skips the check,
where the set is empty by construction.

If a suite's results have to be comparable across machines, attach with the launch flag anyway:
`premain` installs before any application class exists, so nothing depends on which test runs
first and the whole question above never arises. `corpus-eval/pom.xml` does exactly this and gates
on it.

**Idempotency and interaction with `-javaagent`.** All three entry points share a single
at-most-once install gate (an `AtomicBoolean` CAS). If the agent was already attached — via a
launch flag or a prior `selfAttach` — the call returns immediately without attaching again or
double-weaving. `selfAttach()` is therefore safe to call unconditionally even when a
`-javaagent:` flag may already be present, and safe to call concurrently from multiple
threads.

**If the JVM refuses the load.** A JVM started with `-XX:-EnableDynamicAgentLoading`, the
default JEP 451 announces for a future JDK, refuses any agent loaded at runtime. `selfAttach` then
throws an `IllegalStateException` (it does **not** swallow the failure) whose message names that
switch and the `-javaagent:` launch flag, which keeps working (`SelfAttachRefusedTest`).
`-Djdk.attach.allowAttachSelf` is not what decides it: with self-attach off, Byte Buddy attaches
from a helper process instead.

### 3.4 Build snippets for self-attach

These keep a runtime attach quiet and working: `-Djdk.attach.allowAttachSelf=true` lets Byte
Buddy attach in-process instead of from a helper process, and `-XX:+EnableDynamicAgentLoading`
hides the JDK 21+ warning and keeps the load allowed once a JDK refuses it by default. Prefer
[section 3.0](#30-recommended-at-startup-from-the-build) where you can.

**Maven (surefire):**

```xml
<plugin>
  <groupId>org.apache.maven.plugins</groupId>
  <artifactId>maven-surefire-plugin</artifactId>
  <configuration>
    <!-- @{argLine} preserves JaCoCo's late-bound agent argLine -->
    <argLine>@{argLine} -Djdk.attach.allowAttachSelf=true -XX:+EnableDynamicAgentLoading</argLine>
  </configuration>
</plugin>
```

On surefire 3.6.0, `-XX:+EnableDynamicAgentLoading` is required, not cosmetic. Without it the JDK
prints its dynamic-agent warning to `System.err` from the Attach Listener thread, surefire's
output capture fails there, and the attach aborts with `Agent failed to start!`. With the flag
the JDK prints no warning, so surefire 3.5.x and Gradle need it only to keep the log quiet.

**Gradle (Kotlin DSL):**

```kotlin
tasks.test {
    // Allow ByteBuddyAgent.install() to self-attach (disabled by default on JDK 9+).
    jvmArgs("-Djdk.attach.allowAttachSelf=true")
}
```

For **static** attach via `-javaagent` instead, point surefire's `argLine` / Gradle's
`jvmArgs` at the built agent JAR: `-javaagent:/path/to/async-test-agent-<version>.jar`.
