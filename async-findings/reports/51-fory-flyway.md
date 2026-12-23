# Apache Fory 1.7.8 and Flyway 13.13.0: no high or critical defect, Flyway drops interrupts

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. fory-core 1.7.8, flyway-core 13.13.0, H2 2.5.252, read from Maven Central metadata 2026-12-03. Probes `fory/` and `flyway/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, license mock mode.

Picked for severity: a serializer that mixes up buffers hands one caller another's data, and a migration applied twice damages a database.

## Fory: every caller got its own object back

`ForyProbeTest` (8 x 100 = 800 bodies, 16000 round trips), one shared `ThreadSafeFory`, cold, reference tracking and asynchronous compilation on: 0 wrong objects, nothing threw. One run. `NonAtomicConcurrentMapUpdateDetector` (PROMPT) reported `containsKey`-then-`put` per registered class, `AtomicityValidator` and `SharedCollectionDetector` reported at PROMPT; not triaged.

## Flyway: each migration applied once

`FlywayProbeTest` (6 x 40 = 240 bodies): six callers migrate the same empty database at once, 40 databases. 120 migrations reported for 40 x 3, every history correct, nothing threw. One run.

## Flyway drops an interrupt during schema creation retries [medium, true positive]

`InterruptSwallowingDetector` and `InterruptMonitor` (FACT) pointed at `DbSchemas.create:126` and `JdbcTableSchemaHistory$1.call:148`. Read in the 13.13.0 sources: both are `catch (InterruptedException e1) { // Ignore }` around the one-second sleep of a retry loop with up to 10 attempts.

`flyway/plain/InterruptedMigrate.java`, Flyway and H2 only, no agent, a user that may not create the schema. Ranges over 3 runs:

| | `migrate()` ran | interrupt status afterwards |
|---|---|---|
| not interrupted | about 9.2 s | false |
| interrupted at 1.5 s | about 8.5 s | **false** |

A caller cancelling a migration with an interrupt (application shutdown, a deployment timeout) is ignored for the remaining retries and cannot tell afterwards that it was asked. Only the schema creation loop was reproduced; the history table loop was seen by the detector, not driven plain. A search of flyway/flyway issues for a few obvious terms found no matching report. Not reported upstream.

## What this says

No high or critical finding. The two FACT reports were right and pointed at the exact lines. No new async-test-lib issue.

## Not verified

- JDK 27 only, H2 only, one run of each probe under the agent.
- Fory not probed: cross-language mode, class registration while serializing, pooled variants, malformed input.
- Flyway not probed: a real database's advisory locks, repair, placeholders, undo.

## Upstream

The Flyway interrupt finding was reported upstream on 2026-12-07 as [flyway/flyway#4319](https://github.com/flyway/flyway/issues/4319) with `InterruptedMigrateProbeTest`; see [the upstream reports list](../upstream-reports.md).
