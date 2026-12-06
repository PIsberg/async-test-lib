# ModelMapper 3.2.8: no defect under concurrent first use and a shared mapper

Build: `org.modelmapper:modelmapper` 3.2.8 (latest on Maven Central, lastUpdated 2026-10-22), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/modelmapper](../probes/modelmapper). Agent: `includes=com.example;org.modelmapper`, alone and with `fields=true;collections=true`.

Picked for severity: ModelMapper builds and caches `TypeMap`s lazily on first use, which is where a thread-safe claim usually breaks.

## Result

No finding.

| Probe | Setup | Result |
|---|---|---|
| `FirstUse` | a fresh mapper per round, 1 thread, 100 rounds | 100 of 100 destinations correct |
| `FirstUse` | fresh mapper per round, 16 threads released together, 500 rounds | 8,000 of 8,000 correct, no exception |
| `FirstUse` | same with 64 threads | 32,000 of 32,000 correct |
| `Mixed` | one shared mapper with a custom converter; bean to bean, `List` through `TypeToken`, `Map` to bean; 30 s | 1 thread: 16,414,385 correct (10 s); 16 threads: 94,902,980 correct; 64 threads: 107,255,734 correct; 0 wrong, no exception |

## Probe errors that looked like findings

The first `FirstUse` run reported every destination wrong, even with 1 thread: ModelMapper does not read public fields by default. With `setFieldMatchingEnabled(true)` and public field access: correct. A first `Mixed` compile also failed on the converter lambda; a typed `MappingContext` fixed it.

## Upstream search

Not done: no defect to compare.

## async-test-lib

`FirstUseTest`: 8 workers, 1,500 rounds, a fresh mapper per round from `@BeforeEachInvocation`; `detectAll = true`; no assertion.

| Agent | Mappings correct of 12,000 | Test time | Reported |
|---|---|---|---|
| off | 12,000 | 19.3 s | nothing |
| default | 12,000 | 27.6 s | atomicity prompt: `MappingContextImpl.typeMap` "mixed read/write compound access across 8 threads", "state changed between check/use windows" (not examined; the context object is created per `map` call) |
| `fields=true;collections=true` | 12,000 | 89.2 s | nothing |

The fields run was 4.6 times slower than agent off; this is a second data point for #1973. Main was not run.

## Running it

```bash
cd async-findings/probes/modelmapper
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -cp "$CP" com.example.FirstUse
java -Dthreads=64 -cp "$CP" com.example.Mixed
mvn -B test -Dtest=FirstUseTest                 # add -Dprobe.agent= to run without the agent
```

## Not verified

- Concurrent `addMappings`, `createTypeMap` or `validate` while mapping (the project documents configuration as not safe after first use), `Provider`, `Condition`, Jackson and Kotlin modules.
- Whether the `MappingContextImpl.typeMap` prompt is real; Linux and other JDKs; async-test-lib main.

