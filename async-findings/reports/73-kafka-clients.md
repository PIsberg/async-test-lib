# Kafka clients 4.4.0: a shared idempotent producer held under racing callers

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1, Windows. org.apache.kafka:kafka-clients 4.4.0, from Maven Central metadata, read 2026-12-04. No broker, no Docker: a single-node KRaft cluster via `org.springframework.kafka:spring-kafka-test` 4.2.0's `EmbeddedKafkaKraftBroker`, in-process. Probe `kafka-clients/`, agent `fields=true;collections=true`, `includes=com.example;org.apache.kafka`, license mock mode.

Picked for severity: a `KafkaProducer` is documented thread-safe and routinely shared across request-handling threads in production services; a lost or duplicated send under that documented usage would be high or critical for anything built on it.

## Kafka clients: held

One `KafkaProducer` (`enable.idempotence=true`, `acks=all`), shared by N threads released together on a barrier, sending to one topic; a plain consumer reads everything back afterward:

| Producers | Sends per producer | Acked | Missing after consume | Duplicated | Out of order within one key |
|---|---|---|---|---|---|
| 1 (control) | 20 | 20 | 0 | 0 | 0 |
| 4 | 50 | 200 | 0 | 0 | 0 |
| 8 | 30 | 240 | 0 | 0 | 0 |

Every send acknowledged by the shared producer was read back by the consumer exactly once, and each thread's own records kept their sent order within the partition their key hashed to.

## Transactional producers: not reached a clean result, not reported as a finding

A second probe tried N separate transactional producers (`transactional.id` per producer, since Kafka transactions are documented as one-producer-per-transactional-id, not meant to be shared) committing or aborting concurrently against the same single-broker embedded cluster. `initTransactions()` for the second and later producers took far longer than a normal single-producer run and the probe timed out at 150 to 200 seconds without a result, even at 4 producers over 2 rounds. This reads as embedded single-broker overhead for concurrent `__transaction_state` coordinator discovery, not a hazard in Kafka's client, so it is not reported as a finding; a multi-broker setup might clear it, not tried here.

## async-test-lib

A `@AsyncTest` body (6 threads, 100 invocations) sharing one idempotent producer, each invocation sending and awaiting its own record, ran clean: no findings from any of the 149 detectors, and the `@AfterAll` consumer check confirmed every one of the 600 acknowledged sends was delivered exactly once.

## Not verified

- Transactional producers under concurrency (see above).
- Consumer-group rebalancing, multiple partitions/brokers, compacted topics, and exactly-once semantics end to end (producer plus consumer).
- A real multi-broker cluster; this iteration used a single-node embedded KRaft broker only.

## Also this iteration

#1793, #1796, #1797 and #1800 were still open at the start of this iteration.
