# JGroups 5.5.8.Final: a statistics counter loses updates under concurrent senders; Apache HttpClient 4.5.14 clean

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. JGroups 5.5.8.Final and httpclient 4.5.14 are the newest releases without a pre-release suffix in Maven Central metadata (read 2026-12-02). Probes `jgroups/` and `httpclient4/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, 6 threads, license mock mode. Each probe ran once under the agent.

## JGroups 5.5.8.Final: confirmed defect, low severity

**Verdict:** confirmed defect, **low** (a monitoring statistic is wrong, no message is lost). `NAKACK2.num_messages_sent` is a plain `int` (`NAKACK2.java:142`) incremented with `num_messages_sent++` (line 822) by every thread that sends, with no lock and no atomic. The sequence number beside it is atomic (`seqno.incrementAndGet()`, line 800), so the message path is sound; only the counter is not. The value is exposed through `getNumMessagesSent()` (line 307). I did not check how it is published.

**How it was found.** `JGroupsLoopbackProbeTest` (two in-JVM channels on `SHARED_LOOPBACK`, 6 threads x 50 multicasts through one) delivered all 300 messages to the second member, each exactly once, view size 2. That is the invariant I probed and it held. The AtomicityValidator (PROMPT) reported `NAKACK2.num_messages_sent: mixed read/write compound access across 6 threads`, and I followed it into the source. So async-test-lib named a real defect here, at the prompt tier it assigns to this kind of report.

**Reproduction without the agent and without async-test-lib:** `probes/jgroups/plain/SentCounterMain.java`, compiled with `javac` against the jgroups jar alone and run with plain `java` (no `-javaagent`, no JUnit, no async-test-lib on the class path). One channel on `SHARED_LOOPBACK`, 8 threads each calling `send` 5000 times, then `getNumMessagesSent()`:

| run | sent | stat | lost |
|---|---|---|---|
| 1 | 40000 | 38892 | 1108 |
| 2 | 40000 | 39171 | 829 |
| 3 | 40000 | 39369 | 631 |

3 of 3 runs undercount, by 1.6 to 2.8 percent. (An earlier JUnit variant of this repro ran under the probe's agent and lost 1077, 1195 and 1245; I dropped it because it was not agent-free, the mistake report 24 describes.)

**Not verified.** I did not check the neighbouring counters (`num_messages_received` and the other `num_*` fields) for the same pattern, did not read how the managed attribute is consumed, and did not build a patched copy. Directions: make the field a `LongAdder` or `AtomicInteger`, or accept it as a best-effort statistic and say so in its javadoc.

### Draft upstream issue (superseded on 2026-12-07 by the filed issue, see Upstream below)

> `NAKACK2.num_messages_sent` undercounts when several threads send. `NAKACK2.java:822` does `num_messages_sent++` on a plain `int` outside any lock; `getNumMessagesSent()` returns it. 5.5.8.Final, JDK 27, one `SHARED_LOOPBACK` channel, 8 threads x 5000 `JChannel.send`: the counter reads 38892, 39171 and 39369 of 40000. Repro: `async-findings/probes/jgroups/plain/SentCounterMain.java`.

## Apache HttpClient 4.5.14 (legacy `PoolingHttpClientConnectionManager`, max 4): clean

`HttpClient4PoolProbeTest`, the same shape as report 30: 6 x 60 = 360 requests to a local JDK server, each answered with its own path. Every caller got its own body, nothing threw, at most 4 connections leased (max seen 4), 0 leased and 0 pending at the end. Passed. AtomicityValidator (PROMPT) on `org.apache.http.pool.PoolEntry.state`, the pool hand-off again, not verified.

## What this says

- A library defect after eight iterations without one, and the first where the lead came from an AtomicityValidator report on a plain counter. The pattern, a plain `++` statistic beside an atomic sequence number, is cheap to look for in other libraries; I did not measure how common it is.
- Not probed: JGroups' unicast path (`UNICAST3` counters), view changes and merges under load, and fragmentation.

## Not verified

- Only JDK 27 and 5.5.8.Final; three plain runs.
- Whether other JGroups statistics share the pattern.

## Upstream

Reported upstream on 2026-12-07 as [belaban/JGroups#1080](https://github.com/belaban/JGroups/issues/1080), see [the upstream reports list](../upstream-reports.md).
