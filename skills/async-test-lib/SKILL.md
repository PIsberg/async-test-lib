---
name: async-test-lib
description: Write, run and interpret JUnit concurrency stress tests with async-test-lib (@AsyncTest) for Java, Kotlin, Groovy, Scala or Clojure code. Use when code may have a race, deadlock, lost update, visibility bug, unsafe publication or virtual-thread pinning; when a test is flaky under load; when asked whether a class is thread-safe; or when an @AsyncTest failed, printed a finding, or passed and the result needs explaining.
---

# Concurrency tests with async-test-lib

`@AsyncTest` runs a JUnit test body on N threads for M rounds, releases the threads together in every
round, and reports what 179 detectors saw. It needs Java 21 and JUnit Jupiter 5.9.3 or later.

## 1. Set it up

Maven:

```xml
<dependency>
    <groupId>se.deversity.async-test-lib</groupId>
    <artifactId>async-test-lib</artifactId>
    <version>1.17.0</version>
    <scope>test</scope>
</dependency>
<dependency>
    <groupId>se.deversity.async-test-lib</groupId>
    <artifactId>async-test-agent</artifactId>
    <version>1.17.0</version>
    <scope>test</scope>
</dependency>
```

Gradle:

```kotlin
testImplementation("se.deversity.async-test-lib:async-test-lib:1.17.0")
testRuntimeOnly("se.deversity.async-test-lib:async-test-agent:1.17.0")
```

The second artifact is the agent. A `counter++` or an unguarded `HashMap.put` is a plain
instruction or call, so only woven bytecode shows it: **without the agent such a test passes and
reports nothing.** With the artifact on the class path the runner loads the agent by itself and the JVM
prints a warning about it. To start the JVM with it instead, which is the lasting setup, copy the
plugin block from the [quick start](https://github.com/PIsberg/async-test-lib/blob/main/README.md#-quick-start).

The agent weaves only classes under the first three segments of the test's package, or under the
`includes=` it was given. A test in the default package is woven by nothing.

A local run needs `-Dlicense.mock.mode=true`; without it or a key the run stops with
`LICENSE DENIED`. CI sets it by itself. The licence is PolyForm Noncommercial: if the project is
commercial, tell the user that it needs a [commercial licence](https://github.com/PIsberg/async-test-lib/blob/main/README.md#license)
rather than deciding for them.

## 2. Write the test

1. Pick one shared object and one operation or protocol on it. A test that does everything reports
   everything.
2. Create the object anew for each round in `@BeforeEachInvocation`. JUnit's `@BeforeEach` runs once for
   the whole test, so state left by round 1 is still there in round 100.
3. Assert what must hold, in the body or once the run is over. An assertion catches a broken protocol
   that no detector has a pattern for.
4. Set `failOn`. The default is `FailOn.NONE`: findings are printed and the test passes.

```java
package com.example;

import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.RunOutcomes;

class LazyInitTest {

    private static final RunOutcomes OUTCOMES = new RunOutcomes();

    private ConcurrentHashMap<String, Object> cache;

    @BeforeEachInvocation
    void freshCache() {
        cache = new ConcurrentHashMap<>();
    }

    @AsyncTest(threads = 8, invocations = 100, failOn = FailOn.HIGH)
    void valueIsCreatedOncePerRound() {
        cache.computeIfAbsent("key", key -> {
            OUTCOMES.record("created");
            return new Object();
        });
    }

    @AfterAll
    static void createdOncePerRound() {
        OUTCOMES.assertCount("created", 100);
    }
}
```

To make the threads meet in the middle of the body, call `AsyncTestContext.rendezvous()`. Do not build
a `CyclicBarrier` in the test: when one worker throws, the others wait out the round, and the timeout
hides the real failure.

```java
package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicInteger;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;

class MeetInTheBodyTest {

    private final AtomicInteger stock = new AtomicInteger();

    @AsyncTest(threads = 4, invocations = 50, failOn = FailOn.HIGH,
               includes = {DetectorType.RACE_CONDITIONS, DetectorType.ATOMICITY_VIOLATIONS})
    void everyDeliveryIsCounted() {
        int before = stock.get();
        AsyncTestContext.rendezvous();           // all four have read the stock
        stock.addAndGet(5);
        AsyncTestContext.rendezvous();           // all four have delivered
        assertEquals(before + 20, stock.get());
        AsyncTestContext.rendezvous();           // nobody starts the next round early
    }
}
```

## 3. Choose what looks

| Want | Use |
|---|---|
| What suits everyday CI: deadlocks, races, lost updates, leaks | nothing; a bare `@AsyncTest` runs `Preset.ESSENTIALS` |
| That plus virtual threads, I/O, crypto or Kotlin (1.17.0+) | `presets = {Preset.ESSENTIALS, Preset.VIRTUAL_THREADS}`, or `IO_AND_RESOURCES`, `CRYPTO_AND_SECURITY`, `KOTLIN` |
| A build that fails only on certain findings (1.17.0+) | `preset = Preset.CI_GATE, failOn = FailOn.HIGH` |
| Everything, for a first look at suspect code | `detectAll = true` |
| Only the ones that match the suspicion | `includes = {DetectorType.DEADLOCKS, ...}` |
| All but a noisy one | `detectAll = true, excludes = DetectorType.FALSE_SHARING` |
| More pressure | `threads`, `invocations`, or `threadCounts = {2, 8, 32}` for one run per count |
| Platform threads | `useVirtualThreads = false`; workers are virtual by default |
| An interleaving that a seed repeats | `controlledSchedule = true` |

What each detector catches, its severity and its trust tier: the
[detector catalog](https://github.com/PIsberg/async-test-lib/blob/main/docs/DETECTOR_CATALOG.md).

## 4. Read the result

- **A finding carries a trust tier.** `VERDICT` is a defect. `FACT` did happen, and whether it is a bug is
  yours to judge. `PROMPT` asks you to go and check. `ADVISORY` is a performance or hygiene note. Read the
  code at the site it names before calling it a bug, and before calling it noise.
- **A failure prints a seed.** `replaySeed = <seed>L` repeats the random inputs of that round. It repeats
  the thread interleaving only together with `controlledSchedule = true`.
- **A pass is not proof.** Say what ran: how many threads and rounds, which detectors, and whether the
  agent was attached. If the test should have caught something, break the code on purpose once (remove
  the lock) and check that it goes red.
- **A race that only fails without the agent is still a race.** Weaving slows code down and can hide one,
  so run an assertion-based test once more without it: `-Dasynctest.agent=off`, or, where the build passes
  `-javaagent:`, with that argument taken out.
- **An existing suite with many findings** can record them once and fail only on new ones:
  `-Dasync-test.baseline=async-test-baseline.txt -Dasync-test.baseline.update=true`, then without the
  second flag.

Fix the code, not the report: do not raise a timeout, drop a detector or lower `failOn` to get to green
without telling the user what is being given up.

## More

- [Documentation index](https://github.com/PIsberg/async-test-lib/blob/main/docs/INDEX.md)
- [Every option](https://github.com/PIsberg/async-test-lib/blob/main/docs/usage/configuration-options.md)
- [Results and good practice](https://github.com/PIsberg/async-test-lib/blob/main/docs/usage/results-and-practices.md)
- [What the agent does and cannot see](https://github.com/PIsberg/async-test-lib/blob/main/docs/AGENT.md)
- [Kotlin, Groovy, Scala and Clojure](https://github.com/PIsberg/async-test-lib/blob/main/docs/JVM_LANGUAGES.md)
