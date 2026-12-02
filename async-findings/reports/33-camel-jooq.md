# Apache Camel 4.23.0 and jOOQ 3.21.10: no defect found

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. Both are the newest releases without a pre-release suffix in Maven Central metadata (read 2026-12-02); H2 2.5.252 under jOOQ. Probes `camel/` and `jooq/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, 6 threads, license mock mode. Each probe ran once.

Picked for hard invariants: a message router where a lost or doubled message is a count mismatch, and a SQL builder whose rendered text and results must not depend on who else is building.

## Camel 4.23.0 (one started `DefaultCamelContext`): clean

`CamelDirectRouteProbeTest`, 6 x 100 = 600 bodies, each making four calls through a shared `ProducerTemplate`: a direct request/reply that doubles a number, a splitter over three items, a `choice` on parity, and a hand-off to a `seda` queue with two concurrent consumers. Every reply was right, nothing threw, all 600 seda messages arrived and the splitter processed 1800 items (3 x 600). Passed.

Detector output, all PROMPT and none verified: AtomicityValidator on `FilterProcessor.filtered`, `ChoiceProcessor.notFiltered`, `DefaultProducerCache.lastUsedProducer` and `DirectProducer.cachedConsumer`. Each reads as a one-slot or counter cache written by the thread that used it last; none changed an answer.

## jOOQ 3.21.10 (shared `Settings`, a fresh `DSLContext` and H2 connection per body): clean

`JooqSharedDslProbeTest`, 600 bodies: insert a row, select it back, and render an inlined `select ... where ... order by ... limit 3`, compared with the same statement rendered once on the setup thread. All 600 selects returned their own row, every rendering equalled the reference, nothing threw. Passed.

Detector output, PROMPT and not verified: AtomicityValidator on `AbstractTable.tableschema`, and SharedCollectionDetector on three `RegularEnumSet` reports "written by 1 thread, read by 6".

## My probe errors first

Both probes failed on the first run for reasons in the tests, not the libraries. The Camel route used `simple("${body} % 2 == 0")`, and Camel's simple language has no `%` operator (the route failed to build with `SimpleIllegalSyntaxException`); I used a Java predicate. The jOOQ test created the table unquoted, so H2 stored `T` while the query named `"t"`; I quoted the DDL and took the reference SQL from a rendering on the setup thread. Neither failure involved a thread.

## What this says

No library defect, no new false-positive class, no VERDICT-tier report. Not probed: Camel's aggregator, dynamic routes added while exchanges run, and `route stop` under load; jOOQ's `DefaultConfiguration` mutation, record listeners and the `Settings` object being changed after use.

## Not verified

- One run of each probe under the agent, JDK 27 only, 1.15.0 only.
- All detector reports above were read, not reproduced or traced.
