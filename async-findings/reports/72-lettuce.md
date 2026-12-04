# Lettuce 7.9.0 held against jedis-mock: a shared connection, a pool, and async set/get

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1, Windows. io.lettuce:lettuce-core 7.9.0.RELEASE and com.github.fppt:jedis-mock 1.1.21 (the same in-process RESP fake used for the Redisson report), from Maven Central metadata, read 2026-12-04. Probe `lettuce/`; no agent-attached test this iteration (see Not verified).

Picked for severity: Lettuce is one of the two most common Redis clients on the JVM (the other is Jedis); it underlies Spring Data Redis's reactive and async paths. A race in its connection pooling or in matching an async reply to the caller's own request would be high or critical for anything built on it.

## Lettuce: held

N threads released together on a barrier, several rounds each, against one `RedisClient` talking to one jedis-mock server:

| What | Writers | Rounds | Outcome |
|---|---|---|---|
| sync `INCR` on one key, through one shared `StatefulRedisConnection` | 1 (control), 4, 8 | 15 to 30 | 0 lost (every count matched writers × rounds exactly) |
| a `GenericObjectPool` of connections, each borrower running its own `INCR` sequence on its own key | 1, 4, 8 | 15 to 30 | 0 borrowers ended with the wrong final count |
| async `SET` then `GET` of a thread-and-round-scoped key through the async API | 1, 4, 8 | 15 to 30 | 0 of any round's futures resolved to another caller's value |

Lettuce multiplexes every command from every caller through the same connection and the same Netty event loop; this is exactly the design that makes a shared connection safe to race, and the rows above confirm it holds under contention rather than only incidentally working on a single thread.

## async-test-lib

Not run against this library this iteration. A `@AsyncTest` body doing `INCR` on a shared connection built cleanly and ran its 600 invocations, but the `@AfterAll` read afterward threw `IllegalStateException: cannot be started once stopped` from `io.netty.util.HashedWheelTimer.start`, inside Lettuce 7.9's new `MaintenanceAwareExpiryWriter`. The timer backing that feature had been stopped by the time the read ran. Not chased further this iteration: it may be a genuine Lettuce 7.x concurrency issue in the new maintenance-connection path, or an artifact of how the harness drives 600 back-to-back invocations against one connection; worth a dedicated iteration rather than a guess here.

## Not verified

- The `HashedWheelTimer` crash above, and whether it reproduces without async-test-lib attached (not tried against a plain repro this iteration).
- A real Redis or Redis Cluster; jedis-mock only.
- Lettuce's reactive API, cluster/sentinel topologies, pub/sub, and Lettuce's own connection-maintenance/reconnection behavior under a dropped connection.

## Also this iteration

#1793, #1796 and #1797 were still open at the start of this iteration.
