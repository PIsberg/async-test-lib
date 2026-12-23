# netty-socketio 2.0.14: long polling discards the packet after its 50th in a response, and a concurrent leave silently drops a join (HIGH)

Build: `com.corundumstudio.socketio:netty-socketio` 2.0.14 (latest on Maven Central), netty 4.1.130, client `io.socket:socket.io-client` 2.1.2, async-test-lib and async-test-agent 1.15.0, plus main at c6ce35e1e built into a separate local repository, JDK 21.0.13, Windows 11. Probe: [probes/netty-socketio](../probes/netty-socketio). Agent: `includes=com.example;com.corundumstudio.socketio`, alone and with `fields=true;collections=true`.

Picked for severity: a widely used Socket.IO server whose rooms and transports are driven by many netty threads.

## Result

| # | Severity | Finding |
|---|---|---|
| 1 | HIGH | A long-polling response takes a 51st packet off the queue and throws it away. No concurrency needed. |
| 2 | HIGH | A join that runs while another client leaves the same room can be lost: `getAllRooms()` lists the room, broadcasts to it never arrive. |
| 3 | MEDIUM | A long-polling GET that is waiting when the client closes is not answered. |
| 4 | LOW (socket.io-client-java 2.1.2) | Events that arrive before the CONNECT packet are replayed with the event name as an extra first argument. |

### 1. Lost packets

| Run | Result | Patched |
|---|---|---|
| `Encode`, queued 50 / 51 / 101 / 200 | discarded 0 / 1 / 1 / 3 | 0 in all four |
| `Burst` 200 events from the connect listener, default client, 20 connections | 0 complete, 33 events missing (first lacks 50, 101) | 20 complete, 0 missing |
| same, WebSocket only | 20 complete | not run |
| `Upgrade`, steady stream across the upgrade | 2 of 400 connections lost one event; WebSocket only 0 of 400 | not run |

Cause: `PacketEncoder.encodePackets` (and `encodeJsonP`) runs `Packet packet = packets.poll(); if (packet == null || i == limit) break;`. Same on `master` by reading `encodePackets`. [patch/packet_limit.py](../probes/netty-socketio/patch/packet_limit.py) checks the limit before polling.

### 2. Lost room membership

| Run | Not a member after an acknowledged join | Patched |
|---|---|---|
| `Rooms`, 2 threads, 1 room, 20 s | 441,011 of 42,243,923 (and 283,610 of 47,080,527); 1,000 of 1,000 rechecked still missing 5 ms later | 0 of 30,784,863 |
| `Chat`, 2 real WebSocket clients, 60 s | 7 of 66,608 and 4 of 66,277 | 0 of 93,733 |
| `Chat`, 3 clients | 52 of 79,853 | 0 of 168,160 |
| `Chat`, 8 clients | 1 of 368,998 | not run |

In the first `Chat` runs every lost client also missed a broadcast to the room. Cause: `Namespace.leave` removes the room entry with `map.remove(room, Collections.emptySet())` while `join` adds to the same set and rechecks with a lock-free `get`. [patch/room_map.py](../probes/netty-socketio/patch/room_map.py) uses `compute` and `computeIfPresent`. Identical on `master`. [#478](https://github.com/mrniko/netty-socketio/issues/478) (open, unanswered) shows a related symptom. No upstream report of finding 1 was found. Nothing was filed upstream.

### 3. Unanswered poll after close

| Run | Result |
|---|---|
| `PollClose`: waiting GET, then a close packet by POST | POST answered 200, GET still unanswered after 10 s |
| `Burst`, polling only, Java client with its shared OkHttp client, 20 sequential sockets | 8 connected, 12 never did (same with bursts of 0, 1 and 49, and with findings 1 and 2 patched) |
| same with `-DownHttp=true` (an OkHttp client per socket) | 20 connected |

That the held GETs use up the shared client's per-host slots is inferred from these two runs. How long the server holds the GET, and `master`, were not measured. Not patched.

### 4. Client replay

netty-socketio writes events sent in a connect listener before the `40` packet (`Wire`). `Socket.emitBuffered` in socket.io-client-java then passes the whole array, name included, to the listener (read in 2.1.2 and `main`; seen in `Upgrade`).

Reported upstream on 2026-12-07 as [mrniko/netty-socketio#1069](https://github.com/mrniko/netty-socketio/issues/1069), see [the upstream reports list](../upstream-reports.md).

## What held

WebSocket only: 20 of 20 bursts complete, and 400 of 400 streams exact with no connect failures. The 1 and 8 thread `Rooms` controls lost 0 and 2 memberships respectively, none with a single thread; leaving never left a member or an empty room behind.

## async-test-lib

All with `detectAll = true`, agent off, default and `fields=true;collections=true`.

| Test | 1.15.0 | main c6ce35e1e | Detection issue |
|---|---|---|---|
| `RoomsSilentTest` (finding 2, no assertion) | passes while losing 29 / 254 / 2 joins; only report: `SharedCollectionDetector` on the thread-safe set (fields run) | passes while losing 32 / 484 / 7; no report | [#1955](https://github.com/PIsberg/async-test-lib/issues/1955) |
| `RoomsTest` (asserts membership) | fails by its assertion, agent off and default | not run | |
| `PollingLimitTest` (finding 1) | passes, 30 packets lost; default agent reports `Packet` fields of per-thread objects | same | [#1956](https://github.com/PIsberg/async-test-lib/issues/1956) |
| `ReplayTest` (finding 4) | passes with 10 of 10 calls malformed; default agent reports `Configuration` fields | same | [#1957](https://github.com/PIsberg/async-test-lib/issues/1957) |
| `PollCloseTest` (finding 3) | passes; default agent reports `Configuration` fields | not run | [#1958](https://github.com/PIsberg/async-test-lib/issues/1958) |

False reports: `ConcurrentSetTest` (a shared `newSetFromMap(new ConcurrentHashMap<>())`) is reported on 1.15.0 with the agent off and with fields, and is clean on main ([#1690](https://github.com/PIsberg/async-test-lib/issues/1690)). `OwnPacketTest` and `OwnBeanTest` (objects owned by one thread) are reported by `AtomicityValidator` under the default agent; `OwnBeanTest` on both versions, added to [#1871](https://github.com/PIsberg/async-test-lib/issues/1871).

## Running it

```bash
cd async-findings/probes/netty-socketio
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -cp "$CP" com.example.Encode
java -Dtransport=polling -cp "$CP" com.example.Burst
java -Dthreads=2 -cp "$CP" com.example.Rooms
java -Dclients=3 -cp "$CP" com.example.Chat
java -cp "$CP" com.example.PollClose
mvn -B test -Dtest=RoomsSilentTest             # add -Dprobe.agent= to run without the agent
```

## Not verified

- The upgrade loss (2 of 400 connections) was not rerun with the patch, so its cause being finding 1 is inferred from the missing event being number 49.
- The JavaScript client; Redis or Hazelcast stores; findings 1 and 2 with patches under `@AsyncTest`.
