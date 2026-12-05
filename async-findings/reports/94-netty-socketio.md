# netty-socketio 2.0.14: long polling discards every packet past its 50 per response, and a concurrent leave silently drops a join (HIGH)

Build: `com.corundumstudio.socketio:netty-socketio` 2.0.14 (latest on Maven Central), netty 4.1.130, client `io.socket:socket.io-client` 2.1.2, async-test-lib 1.15.0 on the class path but not yet exercised, JDK 21.0.13, Windows 11. Probe: [probes/netty-socketio](../probes/netty-socketio).

## Result

| # | Severity | Finding |
|---|---|---|
| 1 | HIGH | A long-polling response takes a 51st packet off the queue and throws it away. No concurrency needed. |
| 2 | HIGH | A join that runs while another client leaves the same room can be lost: `getAllRooms()` lists the room, broadcasts to it never arrive. |
| 3 | LOW (socket.io-client-java 2.1.2) | Events that arrive before the CONNECT packet are replayed with the event name as an extra first argument. |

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

### 3. Client replay

netty-socketio writes events sent in a connect listener before the `40` packet (`Wire`). `Socket.emitBuffered` in socket.io-client-java then passes the whole array, name included, to the listener (read in 2.1.2 and `main`; seen in `Upgrade`).

## Not verified

- async-test-lib: no `@AsyncTest` probe was run yet, so no detection claim and no detection issue.
- Long polling only: 10 to 20 of 20 connections never connected in `Burst`, also with the patches. The cause is not known.
- The upgrade loss with the patch; the JavaScript client; Redis or Hazelcast stores.
