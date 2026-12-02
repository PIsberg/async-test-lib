# Groovy 6.0.1 and Apache Avro 1.12.2: no defect found, one VERDICT-tier report that is accurate and benign

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. Groovy 6.0.1 and Avro 1.12.2 are the newest versions without an alpha, beta or rc suffix in Maven Central metadata (read 2026-12-02). Probes `groovy/` and `avro/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, 6 threads, license mock mode. Each probe ran once.

Picked because Groovy's metaclass registry and compile caches are old, heavily shared and historically fragile, and Avro caches resolvers and readers per schema.

## Groovy 6.0.1: clean

`GroovyShellProbeTest`, 6 x 50 = 300 bodies, each parsing a script on one shared `GroovyShell` and running it with its own binding (a closure, a `collect`, a `String` method), plus a second `evaluate` through a fresh shell using `collectEntries` and `padLeft` (both go through the shared `MetaClassRegistry`). Every result was the expected number and nothing threw. Passed. The run took 106.7 s under the agent for 300 bodies; I did not measure the same test without the agent, so I make no claim about the cost.

Detector output, all PROMPT and none verified: AtomicityValidator on the vendored ANTLR runtime (`groovyjarjarantlr4...ATNConfig.context` and `cachedHashCode`), and on `org.codehaus.groovy.util.LockableObject.owner`; SharedCollectionDetector on a `BitSet`, a `HashSet` and two `HashMap`s "written by 1 thread, read by 6". `cachedHashCode` is the idempotent lazy-hash idiom; the rest I did not trace.

## Avro 1.12.2: clean, one VERDICT report

`AvroSharedSchemaProbeTest`, 600 bodies on one shared `Schema`, `GenericDatumWriter` and `GenericDatumReader`: a record with a long, a string, an array and a map was encoded and decoded, and `Schema.parse(schema.toString())` compared equal to the shared schema. Every round trip was exact, nothing threw. Passed.

**Detector report: NonAtomicConcurrentMapUpdateDetector, `trust=VERDICT severity=HIGH`, "get-then-put on ConcurrentHashMap ... for key `WeakIdentityHashMap$IdentityWeakReference` performed by 6 threads".** I traced it in the 1.12.2 sources:

- `FastReaderBuilder.getRecordReaderFromCache` (`FastReaderBuilder.java:255-258`) calls `readerCache.computeIfAbsent(readerSchema, ...).computeIfAbsent(writerSchema, k -> new RecordReader())`. The outer map is a `synchronizedMap`, so the first call is atomic. The inner `WeakIdentityHashMap` does not override `computeIfAbsent`, so the inherited `Map` default does get then put on its `ConcurrentHashMap` backing store, outside any lock.
- So the report is accurate: two threads can each put a new `RecordReader`, and the second put replaces the first.
- It is benign in Avro. `createRecordReader` (line 135) does `synchronized (recordReader) { if (stage == NEW) initializeRecordReader(...) }`, so every thread initialises the instance it holds before using it, and the cost is one duplicate initialisation. I found no path that uses an uninitialised reader. The AtomicityValidator reports on `RecordReader.readSteps`, `supplier` and `schema` are written under that same monitor and read after passing through it.
- A thread-local reading is ruled out: `GenericDatumReader` keeps its own resolver cache in a `ThreadLocal`, and control E35 (a `ThreadLocal` map) and E37 (the Avro wrapper shape) are both silent, while E36 (one shared map) fires. So the detector does handle thread confinement, and this report is about the shared map in `FastReaderBuilder`.
- Reproduced in a control: E39 (get, null check, put of a fresh object, then `synchronized` on it) and E38 (the Avro form through an inherited `computeIfAbsent`) both grade VERDICT on 1.15.0. By design: the #1634 fix demotes a miss-only fill to PROMPT only when the racers put `equals()` values (`noteFill`, `sameFill`), because "the agent cannot see whether the check also decided other work". Fresh objects with identity equality stay VERDICT.
- Not a clear false positive, so no bug filed. The open question, whether a fresh-value fill whose racers then lock the value could be a PROMPT, is unmeasured and is filed as an idea: #1693 ([P4]).

## What this says

- No library defect. A plain cache with a lost update draws a finding, as in earlier iterations (#1604); here the grade is the question, not the detection.
- Not probed: Avro's `SpecificData` and `ReflectData` class caches, schema resolution with evolving schemas, and Groovy's `ExpandoMetaClass` mutation while scripts run.

## Not verified

- One run of each probe under the agent, JDK 27 only, 1.15.0 only.
- The Groovy detector reports were read, not reproduced or traced.
- That no Avro path reads an uninitialised `RecordReader` is from reading `createRecordReader` and `RecordReader`, not from an exhaustive trace of every caller.
