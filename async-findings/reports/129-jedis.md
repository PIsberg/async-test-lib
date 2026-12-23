# Jedis 8.1.0: concurrent subscribe() on one JedisPubSub silently loses about a quarter of the channels; isSubscribed() is a plain field read

Build: `redis.clients:jedis` 8.1.0 (latest on Maven Central, maven-metadata read 2026-12-06) against `com.github.fppt:jedis-mock` 1.1.21 (latest), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 27.0.1.1, Windows 11, 16 cores. Probe: [probes/jedis](../probes/jedis). Agent: `includes=com.example;redis.clients.jedis`, default and with `fields=true;collections=true`.

Picked for severity: the most widely deployed Java Redis client; `JedisPool` is shared by every request thread and a mixed-up reply or lost command corrupts application state or cache.

## Result

Two defects in the pub/sub path, none in the pool, pipeline or transaction paths. The mock is a plain RESP server; the defect is on the client's write path (see the control below).

| Probe | Setup | Result |
|---|---|---|
| `Plain.poolIncr` | 8 threads x 500 borrow, INCR one key | 4,000 of 4,000 |
| `Plain.poolOwnKeys` | 8 x 500 set then get of an own key | 0 wrong |
| `Plain.pipeline` | 8 x 100 pipelines of 20 sets then 20 gets | 0 wrong |
| `Plain.multiExec` | 8 x 100 MULTI, INCR, INCR, GET, EXEC | 800 of 800 |
| `Plain.watchCas` | 8 x 50 WATCH/GET/MULTI/SET/EXEC retry loops | counter 400 = 400 commits, 1,628 retries |
| `Plain.pubsub` | 1 subscriber, 8 publishers x 100, then `unsubscribe()` from main | 800 of 800, subscriber thread ends |
| `Plain.brokenReturn` | connection disconnected under a borrowed Jedis, then close | next borrow works |
| `Plain.poolSizeLimit` | maxTotal 3, 8 threads | never more than 3 borrowers at once |
| `Plain.unified` | `RedisClient` (the 8.x replacement for `JedisPooled`), 8 x 500 | 0 wrong, counter 4,000 |
| `Pub conc` (agent-free) | 8 threads x 50 `sub.subscribe("ch<id>_<i>")` on ONE live `JedisPubSub` | **289 to 310 of 401** channels subscribed, three runs; `PUBSUB CHANNELS` on the server agrees with the callbacks; 0 exceptions anywhere |
| `Pub conc` with `-Dlocked=true` | same, each call inside `synchronized (sub)` | 401 of 401, three runs |
| `Pub conc` with patch | same as the first row, `JedisSafeAuthenticator` patched (below) | 401 of 401, three runs |
| `Pub spin` (agent-free) | watcher spins `while (!sub.isSubscribed())` for up to 1e9 iterations while another thread subscribes | round 0 sees it; rounds 1 to 5 never do (about 1 s each); a cold call to `isSubscribed()` right after returns true |

### Defect 1: concurrent subscribe/unsubscribe/ping on one JedisPubSub loses commands (medium)

`JedisSafeAuthenticator.sendAndFlushCommand` (8.1.0, lines 25 to 53) looks like it serializes senders with `pendingTokenRef` and `commandSync`, but the lock is taken only when a re-authentication token is pending. With no token, thread A swaps in `PLACEHOLDER_TOKEN` and sends without a lock; thread B sees the placeholder, takes an uncontended `commandSync` and also sends; either one's `finally` resets the ref to null so a third sender skips the lock too. Both then write into the connection's `RedisOutputStream`, whose `count` and buffer are plain fields. Bytes are lost or overwritten and no exception is thrown: 24 to 28 percent of 401 SUBSCRIBE commands never reached the server.

Calling `subscribe(channel)` from several threads on a live subscription is the documented way to add channels while the listener thread blocks in `Jedis.subscribe`. The loss is silent: messages on the dropped channels are never delivered.

Patch (`probes/jedis/JedisSafeAuthenticator-sendLock.diff`, a private lock around `client.sendCommand(cargs); client.flush();`, compiled and put first on the classpath): 401 of 401 in three runs, against 289 to 310 without it. The external-lock control gives the same, which also rules out the mock server.

### Defect 2: `isSubscribed()` and `getSubscribedChannels()` read a plain int (low)

`JedisPubSubBase.subscribedChannels` is a non-volatile int written by the subscriber thread in `process()` and read by any thread through the public `isSubscribed()`. A wait loop on it is not guaranteed to terminate: after JIT compilation the read is hoisted and the loop saw `false` for 1e9 iterations in 5 of 6 rounds while the subscription was live. Code that waits on `onSubscribe` or a latch is not affected. Not fixed by a patch run; the fix is `volatile`, which I did not run.

## Upstream search

`gh search issues --repo redis/jedis` for "isSubscribed volatile", "JedisPubSub subscribe thread", "concurrent subscribe lost", "pubsub thread safe": no result. "JedisSafeAuthenticator" finds one closed issue, #4780 "RESP3 Pub/Sub can fail on fast AUTH or PING replies", which is the reply side and does not mention concurrent senders. Neither defect is known upstream as far as that search shows. Nothing was posted upstream.

Reported upstream on 2026-12-07 as [redis/jedis#4873](https://github.com/redis/jedis/issues/4873) (defect 1; defect 2 offered there), see [the upstream reports list](../upstream-reports.md).

## async-test-lib

`PubSubTest`: 8 workers x 50 rounds, each calling `sub.subscribe` on one live `JedisPubSub`; `detectAll = true`. `PoolTest`: 8 x 100 borrow, INCR, set/get, pipeline, MULTI/EXEC on one `JedisPool`; `detectAll = true`.

| Agent | Test | Subscribed / correct | Reported |
|---|---|---|---|
| off | PubSubTest | 336 of 400 | nothing |
| default | PubSubTest | 312 of 400 | nothing |
| `fields=true;collections=true` | PubSubTest | 296 of 400 | `AtomicityValidator` PROMPT: `RedisOutputStream.count` mixed read/write compound access and TOCTOU window across 8 threads (the defect's root field); the test still passes |
| off | PoolTest | all correct | nothing |
| default | PoolTest | all correct | `AtomicityValidator` PROMPT: `Response.set` and `Jedis.dataSource` written by 8 threads |
| `fields=true;collections=true` | PoolTest | all correct | `AtomicityValidator` PROMPT on `RedisInputStream.limit/count`, `RedisOutputStream.count`, `Jedis.dataSource/transaction/pipeline` across 2 threads |

The default agent did not see Defect 1; `fields=true` named the field but at PROMPT trust, so nothing fails. The PoolTest reports are false positives: each pooled `Jedis` and its streams are handed over through commons-pool2's `GenericObjectPool` (a lock-based deque), so each use happens-before the next, and no value was wrong (0 wrong in 800). Defect 2 was not run through `@AsyncTest`. Drafts: `drafts/jedis-issue-1.md` (detection gap), `drafts/jedis-issue-2.md` (pool hand-off false positive).

## Running it

```bash
cd async-findings/probes/jedis
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -cp "$CP" com.example.Plain 8 500
java -cp "$CP" com.example.Pub conc 8 50       # add -Dlocked=true for the control
java -cp "$CP" com.example.Pub spin
mvn -B test -Dtest=PubSubTest                  # add -Dprobe.agent= to run without the agent
```

## Not verified

- `JedisCluster` and `JedisSentinelPool` (jedis-mock offers neither a cluster nor a sentinel topology), a real Redis server, RESP3, token-based authentication (the re-auth branch of the authenticator).
- A `volatile` patch for Defect 2, and Defect 2 under `@AsyncTest`.
- Whether concurrent `subscribe` from several threads is a supported use; the Javadoc does not say it is thread-safe, the lost command is silent either way.
- Linux, JDK 25, async-test-lib main. The unlocked loss rate varies per run (289 to 336 of 400 to 401).
