# logstash-logback-encoder 9.0: no defect; async-test-agent fields=true crashes on a Disruptor Sequence (async-test-lib bug)

Build: `net.logstash.logback:logstash-logback-encoder` 9.0 (latest on Maven Central, lastUpdated 2025-10-26) with `logback-classic` 1.5.18, async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13 and 25.0.5, Windows 11, 16 cores. Probe: [probes/logstash-logback](../probes/logstash-logback). Agent: `includes=com.example;net.logstash.logback`, alone and with `fields=true;collections=true`.

Picked for severity: the common JSON log pipeline in Spring and Quarkus services, with an async appender on the LMAX Disruptor.

## Result (library)

No defect. Events are dropped when the ring buffer is full by default (`appendTimeout` 0, with a warning every 1,000 drops: read in `AsyncDisruptorAppender`), which is documented behaviour, not a bug.

| Probe | Setup | Result |
|---|---|---|
| `Drain` direct | `FileAppender`, 16 threads x 5,000 | 0 missing, 0 duplicated |
| `Drain` async | 1 thread x 5,000 | 0 missing |
| `Drain` async, ring 65,536 | 16 x 5,000; 48 x 3,000 | 13,697 and 73,100 missing (ring overflow, by design); 13,410 on a repeat |
| `Drain` async, ring 8,192 | 16 x 5,000 | 69,281 missing (overflow) |
| `Drain` async, ring 2,097,152 (cannot overflow) | 16 x 5,000; 48 x 3,000 | 0 missing, 0 duplicated; `ctx.stop()` 1.3 s and 1.9 s |

## Finding in async-test-lib (bug)

With `fields=true`, `AsyncAppenderTest` (8 workers, 3,000 rounds, ring 2,097,152) errors in the first round: `java.lang.InternalError: Field not found at offset` from `ReferenceSlots.describe(ReferenceSlots.java:88)`, reached from `TelemetryRegistry.compareAndSetLong` via `Sequence.compareAndSet` (Disruptor). The same crash happens in a plain `Drain` run with only the agent (`fields=true`, JDK 21 and 25): all four logging threads die. Default agent and agent off: 24,000 of 24,000 lines.

Cause (read, then reproduced without any library): `Sequence` calls `findVarHandle(Sequence.class, "value", long.class)` but `value` is declared in the superclass `Value`. `VarHandle.describeConstable()` throws `InternalError` for an inherited field (JDK 21.0.13 and 25.0.5, `Min.java`: declared field describes fine, inherited field throws). `ReferenceSlots.describe` only catches `RuntimeException`. Fix not tried; issue [#1979](https://github.com/PIsberg/async-test-lib/issues/1979) [P2] (label `bug`).

| Agent | Result | Reported |
|---|---|---|
| off | 24,000 of 24,000 lines, 42.7 s | nothing |
| default | 24,000 of 24,000, 38.6 s | atomicity prompt on the shaded `MultiProducerSequencer.available` (a per-sequencer array slot, not examined) |
| `fields=true;collections=true` | test error in round 1, 0 events | `InternalError` as above |

## Running it

```bash
cd async-findings/probes/logstash-logback
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dring=2097152 -cp "$CP" com.example.Drain
java -javaagent:async-test-agent-1.15.0.jar="includes=net.logstash.logback;fields=true" -Dlicense.mock.mode=true -Dring=2097152 -cp "$CP" com.example.Drain   # InternalError
java Min.java                                  # no library: describeConstable on an inherited-field VarHandle
mvn -B test -Dtest=AsyncAppenderTest            # add -Dprobe.agent= to run without the agent
```

## Not verified

- Other Disruptor users under `fields=true` (Log4j 2 async loggers): not run here; the same `Sequence` class is used. A fix, and whether main still crashes.
- Logstash TCP and UDP appenders, Linux and macOS.

