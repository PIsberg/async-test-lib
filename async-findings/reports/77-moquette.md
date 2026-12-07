# Moquette 0.18.2: acknowledged QoS 1 and 2 messages are lost (high)

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. Moquette broker **0.18.2** (latest GitHub release, read 2026-12-04), embedded. It is not on Maven Central (latest there: 0.17) and its JitPack build of `v0.18.2` fails, so the jar comes from the release asset `distribution-0.18.2-bundle.tar.gz` (sha256 `a1862ccde6bcd6424a15bf6dc228843564f126cbdfa3444e3ddeeeef5b25e374`; `moquette/fetch.sh`). Netty 4.2.21.Final, h2-mvstore 2.5.252, HikariCP 7.1.0, commons-codec 1.23.0, slf4j 2.0.20, Eclipse Paho mqttv3 1.2.5 (each the latest in Maven Central metadata, read 2026-12-04), JDK 27.0.1.1, Windows 11. The bundle ships older ones (netty 4.1.116.Final, h2-mvstore 2.1.214, HikariCP 2.4.7, commons-codec 1.15, slf4j 1.7.36); the probe first ran with those, and the findings below reproduced with both sets. Numbers are from the latest set unless a line says "bundle set". The 0.17 comparisons were run only with the bundle set. Probe `moquette/`, agent `fields=true;collections=true`, `includes=com.example;io.moquette;org.eclipse.paho`, license mock mode.

Picked for severity: an MQTT broker's QoS 1 and 2 are a promise that an acknowledged message arrives. Losing one is data loss.

"Acknowledged" below means the publisher received the broker's PUBACK (QoS 1) or PUBCOMP (QoS 2). "Lost" means a persistent subscriber (clean session off) never received it.

| Finding | Severity | 0.18.2 | 0.17 | `main` (4a262921) |
|---|---|---|---|---|
| At most 32 messages wait for a session; the rest are discarded | high | yes | no | constant still 32 (read) |
| A new publish after a reconnect replaces an unacknowledged one | high | yes | yes | same lines (read) |
| SUBSCRIBE sent right after CONNACK can drop the connection | low | 9 of 4000 (bundle set: 4) | 4 of 4000 closed, cause not verified | not run |

## 1. A session holds 32 waiting messages; the broker acknowledges the rest and discards them [high]

`Offline.java` (no async-test-lib): one publisher, one persistent subscriber that is away, then reconnects. Segmented queue (the default):

| Published | 10 | 32 | 33 | 100 | 1000 |
|---|---|---|---|---|---|
| 0.18.2, QoS 1 and QoS 2 | 10 | 32 | 32 | 32 | 32 |
| 0.17, QoS 1 and QoS 2 | 10 | 32 | 33 | 100 | 1000 |

Every publish was acknowledged. With `persistence_enabled=false` 0.18.2 also stops at 32; with the H2 queue it stops at 33 (both bundle set).

A **connected** subscriber is affected too once publishers outrun it: the 10-slot in-flight window fills, then the 32-slot queue. `Plain.java`, 8 publishers, 200 messages each, three runs:

| Subscriber | 0.18.2 delivered of 1600 | 0.18.2 with the cap removed |
|---|---|---|
| connected, QoS 1, a connection per publisher | 1073, 1198, 1069 | 1600 in all 3 |
| connected, QoS 2, a connection per publisher | 988 (1599 acknowledged), 969, 953 | 1600 in all 3 |
| connected, QoS 1, one shared publisher connection | 1312, 1416, 1466 | 1600 in all 3 |
| away, QoS 1 and QoS 2 | 32 in all 6 | 1600 in all 6 |

With the bundle set one run delivered 779, 1156, 1594 and 32. One publisher against a connected subscriber lost nothing (200 of 200, `Diag.java`, bundle set).

**Cause (read and verified).** `BrokerConstants.MAX_ELEMENT_IN_QUEUE = 32`. All three queues throw when full, and `Session.sendPublishInFlightWindowOrQueueing` catches it and logs `Message was dropped: Queue capacity of 32 has been reached` at **INFO**. The publisher has already been, or is then, acknowledged. Compiling the four classes that use the constant with a huge value over the released jar delivered everything.

**This is a deliberate cap with a large side effect.** It arrived in 0.18.1 as the fix for [GHSA-7f46-5777-wf44](https://github.com/moquette-io/moquette/security/advisories/GHSA-7f46-5777-wf44) (unbounded queue growth when a slow subscriber withholds PUBACK). The ChangeLog says "Add a length max to the session queues". It is a compile-time constant: no setting in `IConfig` or `moquette.conf` changes it, and a text search of the repository's docs found no mention beyond the ChangeLog. A bounded queue is reasonable; 32, fixed, silent at WARN and above, and applied to offline sessions is what makes this loss a surprise. Upstream search for the drop message, "capacity of 32" and issues created since 2026-07-30: no report found.

## 2. After a reconnect, new publishes overwrite unacknowledged ones [high]

MQTT 3.1.1 section 4.4 requires a broker to resend unacknowledged publishes when a persistent session reconnects. `Collide.java` (no async-test-lib, one thread, a subscriber written on a bare socket in `RawSub.java`): read N publishes, acknowledge none, drop the connection, reconnect, publish M more, acknowledge everything, watch for 25 s.

| Unacked N, then new M | 0.18.2 redelivered | 0.17 redelivered | 0.18.2 patched |
|---|---|---|---|
| 1, 0 | 1 | 1 | 1 |
| 1, 1 | **0** | **0** | 1 |
| 1, 1 published while the subscriber was away | **0** | **0** | 1 |
| 8, 0 | 8 | 8 | 8 |
| 8, 3 | **5** | **5** | 8 |
| 8, 8 | **0** | **0** | 8 |
| 8, 8 after staying away 6 s | 8 | **0** | 8 |

QoS 1 and QoS 2 (no PUBREC sent) gave the same table. The log of what the subscriber read shows it directly: after `old0#1` goes unacknowledged, the new connection delivers `new0#1`, the same packet id, and `old0` never returns.

**Cause (read, then verified by patch).**

1. For MQTT 3.1.1, `Session.resendInflightNotAcked` takes its list from `inflightTimeouts.drainTo`. That is a `DelayQueue`, so it yields only packets sent more than 5 s ago. Younger ones are not resent at reconnect.
2. Each `MQTTConnection` starts its packet id counter at 0.
3. The next publish does `inflightWindow.put(packetId, ...)`; on a hit it releases the old message ("replace existing slot"). Nothing is logged.

`moquette/patch/packet-id-skips-inflight.py` makes new publishes skip ids still in flight; compiled over the released jar, all 16 cases redelivered. It confirms the cause and is not a complete fix: the old messages then arrive after the new ones, and MQTT asks for the original order. Resending the whole in-flight window at reconnect, before anything else, would address both.

**Under churn.** `RawFlap.java`: one publisher (600 messages, 8 ms apart), a bare-socket subscriber that disconnects every 40 to 100 ms, then a final reconnect with a 15 s quiet window. QoS 1 and QoS 2, three runs each:

| Broker | QoS 1 lost per run | QoS 2 lost per run | Without reconnects |
|---|---|---|---|
| 0.18.2 | 5, 1, 0 | 0, 0, 1 | 0 of 600 in all 6 |
| 0.18.2, cap removed | 1, 2, 1 | 3, 1, 0 | 0 of 600 in all 6 |
| 0.18.2, cap removed and packet id patch | 0, 0, 0 | 0, 0, 0 | 0 of 600 in all 6 |

The amount varies a lot between runs: with the bundle set the cap-removed broker lost 79, 1, 3 (QoS 1) and 0, 0, 0 (QoS 2). No "Message was dropped" line appears in any of these runs, so this loss is separate from finding 1.

`Plain.java` and `Flap.java` also reconnect a Paho subscriber, but they wait only 5 s of quiet at the end, which is no longer than the broker's resend delay. Their reconnect counts may include late messages and are not quoted here.

Upstream search ("inflight reconnect", "packet id lost", pull requests for "inflight resend"): no report of this found. [#697](https://github.com/moquette-io/moquette/pull/697) (merged 2023-01) introduced the version-dependent resend.

## 3. SUBSCRIBE immediately after CONNACK can be refused [low]

`ConnectThenSubscribe.java`: connect, read CONNACK, subscribe at once. 0.18.2 closed the connection instead of answering in 9 of 4000 attempts and logged `SUBSCRIBE received on already closed connection` 9 times (bundle set: 4 and 4). `MQTTConnection` flushes CONNACK and sets `connected = true` only in the write's listener; `processSubscribe` drops any connection where it is still false (read). The client sees the close, so nothing is silent. With the bundle set it also cost two `RawFlap.java` runs everything (0 of 600): that probe does not wait for SUBACK, and never became subscribed.

## async-test-lib

`MoquetteProbeTest`, `@AsyncTest` with 8 threads against one embedded broker, each with its own topic and clients:

| Test | Result |
|---|---|
| connected subscriber, 20 publishes (control) | passed |
| persistent subscriber away, 50 publishes | failed: expected 50, was 32, on all 8 threads |
| unacknowledged publish after reconnect | failed: lost, got only `new#1`, on all 8 threads |

The default selection ran 12 of 149 detectors. All 14 finding lines were InterruptMonitor or AtomicityValidator results in Paho, the client; none named a Moquette class. Moquette's work runs on its own Netty and session threads, and the runner reported the field accesses there as unattributed. The Paho findings were not triaged. Both losses here are sequential logic, which a single-threaded repro shows; no detector is aimed at them. No new async-test-lib defect.

## Not verified

- `main` was read, not built or run.
- MQTT 5 subscribers. Their resend path lists the whole in-flight window, so finding 2 may not apply.
- A broker restart with persisted queues.
- An early bundle-set `Plain.java` run stalled in its takeover scenario (four clients, one client id) and was killed after 600 s. With a time limit, Paho reported 3 to 5 connect timeouts in 4 to 7 rounds. A bare-socket version got a CONNACK on all 400 connections on both versions, and 0.18.2 (bundle set) logged 299 "CONNACK is sent but the session created can't transition in CONNECTED state". The timeouts are unexplained.

## Also this iteration

- Under reconnect churn 0.18.2 logged a `NullPointerException` in `Session.pubAckReceived` (`mqttConnection` is null). Already reported and closed upstream as [#995](https://github.com/moquette-io/moquette/issues/995); the session loop continued.
- Netty reported `ByteBuf` leaks during the first runs. Not investigated.

## Upstream

Reported upstream on 2026-12-07: finding 1 (the 32-message cap) as [moquette-io/moquette#1037](https://github.com/moquette-io/moquette/issues/1037); finding 2 (packet ids reused) was already reported upstream as #1031, and `PacketIdProbeTest` was run against its fix PR [#1014](https://github.com/moquette-io/moquette/pull/1014#issuecomment-7490755435) (green). See [the upstream reports list](../upstream-reports.md).
