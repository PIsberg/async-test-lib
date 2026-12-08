# 90. QuickFIX/J 3.0.2: a reset that runs while the application sends damages the message store, and an order is never delivered (high)

Build: `org.quickfixj:quickfixj-core:3.0.2` (latest on Maven Central, read from `maven-metadata.xml`; its dependencies `quickfixj-base` and `mina-core` as its POM resolves them), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13.1, Windows 11. Probe: [`probes/quickfixj/`](../probes/quickfixj/). Agent: `includes=com.example;quickfix`, default options, then `fields=true;collections=true`, then `detectAll = true`.

Picked for severity: a FIX engine carries orders and executions, and its contract is that a message handed to a session is stored under a sequence number and resent until the counterparty has it.

## Result

`Session.send` from application threads while the session is reset: by `ResetOnDisconnect=Y` (and the same method serves the session schedule, `ResetOnLogon`, `ResetOnLogout` and `Session.reset()`; only `ResetOnDisconnect` and `reset()` were run).

### Over loopback

`Reset`: initiator and acceptor in one JVM, `FileStore`, `ResetOnDisconnect=Y`, 4 threads sending, the acceptor drops the connection each round. After each logon, 200 new orders are sent and the client store is read back for every number below the next one.

| | rounds | rounds with a damaged store | an order that never reached the server | store errors logged |
|---|---|---|---|---|
| 3.0.2, 12 runs | 275 | 3 | 3 | not counted |
| 3.0.2, 8 more runs | 165 | 2 | at least 1 | 3,523 |
| 3.0.2, nothing being sent during the drop | 15 | 0 | 0 | 0 |
| with `patch/reset_lock.py`, 4 runs | 100 | 0 | 0 | not counted |
| with `patch/reset_lock.py`, 8 more runs | 200 | 0 | 0 | 0 |

A damaged round looks like this:

```
stored under 1: 8=FIX.4.4|9=88|35=D|34=2|49=CLIENT40808x1|...|11=13-1-517|55=ABC|10=125|
the order numbered 1 was 13-2-540, the server has it: false
```

The store holds message 2 under number 1. A resend of 1 sends message 2 again, so order `13-2-540`, which was given number 1 after the reset, cannot be recovered from the store, and the server does not have it. The server then saw `Invalid SequenceReset: newSequence=2 < expected=3` and rejected it (from a further run of the same probe, not counted in the table). The session stayed logged on and 50 later orders arrived, so apart from that reject nothing says an order is gone.

In one damaged round of the second batch the slot was empty instead and the order numbered there had reached the server.

The 3,523 store errors are a second effect: a `send` that meets the closed files fails with `java.io.IOException: Stream Closed`, logged as `Error reading/writing in MessageStore`, and returns `false` without storing the message. The patched runs logged none.

### Without a network

`Local`: one session, never connected; 4 threads call `send` (up to 200 each), another calls `reset()` once, then 20 more messages; the store is checked after all have returned. 500 rounds, two runs of the first row:

| | `FileStore` | `CachedFileStore` | `MemoryStore` |
|---|---|---|---|
| 3.0.2, rounds with a damaged store | 37, 13 | 32, 24 | 51, 184 |
| 3.0.2, `reset()` after the senders stopped (`-Dafter=true`) | 0, 0 | 0, 0 | 0, 0 |
| with `patch/reset_lock.py` | 0, 0 | 0, 0 | 0, 0 |

The file stores keep a message under the wrong number; the memory store loses it (`1 missing and 0 wrong`).

## Cause

**Read, confirmed by patch.** `Session.sendRaw` holds `SessionState`'s outgoing sequence number lock while it numbers and stores a message. `Session.resetState` calls `state.reset()` without it, and none of the three stores synchronizes. `FileStore.reset` closes and deletes the files, reopens them and ends with `messageFileWriter.seek(messageFileWriter.length())`; a `set` between the `length()` and the `seek` writes its message, the writer is moved back, and the next message overwrites it while both index entries keep offset 0. The other interleavings (a `set` on a closed stream, an index entry cleared after it was added) were not traced one by one.

[`patch/reset_lock.py`](../probes/quickfixj/patch/reset_lock.py) takes the sender lock around `state.reset()`. The lock is reentrant, so the reset from inside `sendRaw` (a logon with `ResetSeqNumFlag`) still works. It is a candidate: deadlock against every caller of `resetState` was not analysed, and QuickFIX/J's own tests were not run against it.

`master` (`6f20b7ed`, 2026-11-30) has the same `resetState` and the same `FileStore.initialize`. Read, not built.

## Upstream search

`quickfix-j/quickfixj` issues and pull requests, 2026-12-05, queries: reset FileStore, reset send race, ResetOnDisconnect, Stream Closed, MessageStore thread safe, FileStore concurrent.

- [#687](https://github.com/quickfix-j/quickfixj/issues/687) (closed): `Stream Closed` when a send meets the store being reopened by `RefreshOnLogon`. The answer was that the stores are not synchronized and `RefreshOnLogon` is for failover. It reports the exception, not damage, and not a reset.
- [#399](https://github.com/quickfix-j/quickfixj/issues/399) and [#540](https://github.com/quickfix-j/quickfixj/issues/540) (open): a `FileStore` stuck after a stream is closed for outside reasons (full disk, shared files).
- [#1345](https://github.com/quickfix-j/quickfixj/pull/1345) (open) keeps unsent messages across a scheduled reset. It concerns messages stored before the reset, not sends that run during it.

Nothing found that reports a wrong message stored under a number, or a lost order, from a concurrent reset. Nothing was filed upstream.

Reported upstream on 2026-12-07 as [quickfix-j/quickfixj#1402](https://github.com/quickfix-j/quickfixj/issues/1402), see [the upstream reports list](../upstream-reports.md).

## What held

`Reconnect`, no reset: 4 threads sending, the acceptor dropping the connection every 1.5 s for 20 s, 7 drops each.

| store | orders sent | never arrived | delivered to the application twice | resent with `PossDupFlag` |
|---|---|---|---|---|
| `FileStore` | 153,534 | 0 | 0 | 91,795 |
| `CachedFileStore` | 157,072 | 0 | 0 | 90,285 |
| `MemoryStore` | 164,267 | 0 | 0 | 83,798 |

## async-test-lib

`SessionResetTest`: 8 threads share a session with a `FileStore`; in `sendWhileReset` one calls `reset()` while the others send, in the control `sendOnly` none does. An `@AfterEachInvocation` reads the store back. With `-Dcount=true` it counts damaged rounds instead of failing on the first.

| run | damaged rounds of 200 (`sendWhileReset`) | detector reports |
|---|---|---|
| agent off | fails; 6 and 8 when counted | `AtomicityValidator` on a field of the probe only |
| default agent | 5 to 11 | `AtomicityValidator`: `MemoryStore.nextSenderMsgSeqNum`, `SessionState.lastSentTime`, three `Message` and `FieldMap` setters, **the same in the control** |
| `fields=true;collections=true` | 6 to 10 | `AtomicityValidator`: `FileStore.senderSequenceNumberFile`, `headerDataOutputStream`, `messageFileWriter`; the control reports only a field of the probe |

With `fields=true;collections=true` the reports name the three objects the reset replaces under the senders, and the control is silent about the library: the detectors separate the two tests. Run alone, `sendOnly` damaged no store (200 rounds, default and `fields=true` agent).

- **[#1871](https://github.com/PIsberg/async-test-lib/issues/1871) [P1]** (new): with default agent options a setter on an object only one thread sees is reported as "written by 8 threads with no lock". `SetterControlTest` is the control; main at b0e4f7b94 does the same.
- The default-agent line on `MemoryStore.nextSenderMsgSeqNum` appears in the control, where every access is under the sender lock: the pattern of #1866.
- With `detectAll = true` and `fields=true;collections=true` on 1.15.0, `LockLeakDetector` reported a `ReentrantLock` held for 5.7 to 21.5 s. The time was real: the longest `send()` measured in the test was 6,079 ms against a 6,078 ms report. Sampled stacks put the holder in `TelemetryEventBuffer.publish` and `AbstractInstanceDetector.releaseCollected`, or in a file write; GC pauses totalled 1.3 s with none over 85 ms. With `detectAll` and default agent options the longest `send()` was 145 to 169 ms. Main at b0e4f7b94 gave 185 to 962 ms in 5 runs and no report, so no issue was filed.

## Running it

```bash
cd async-findings/probes/quickfixj                # JAVA_HOME must be a JDK 21
mvn compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
J="$JAVA_HOME/bin/java"; L=-Dorg.slf4j.simpleLogger.defaultLogLevel=off
CP="target/classes;$(cat target/cp.txt)"          # ':' instead of ';' on Linux
"$J" $L -cp "$CP" com.example.Local                      # -Dstore=file|cachedfile|memory -Dafter=true
"$J" $L -Dreset=true -cp "$CP" com.example.Reset          # stops at the first damaged store; repeat. -Dquiet=true is the control
"$J" $L -cp "$CP" com.example.Reconnect                   # no reset; -Dstore=
# patch: unzip quickfix/Session.java from the quickfixj-core 3.0.2 sources jar into SRC, then
#   python -I patch/reset_lock.py SRC/quickfix/Session.java target/patch-src
#   javac --release 21 -proc:none -cp "$(cat target/cp.txt)" -d target/patch-classes target/patch-src/Session.java
#   and put target/patch-classes first on the class path
mvn test -Dprobe.agent=                           # @AsyncTest, agent off; plain mvn test for default agent options
```

`mvn test` fails on purpose in `sendWhileReset`.

## Not verified

- Linux and macOS. The overwrite depends on timing, and rates here moved by a factor of 3.6 between two runs.
- `JdbcStore`, `SleepycatStore`, `ThreadedSocketAcceptor` and `ThreadedSocketInitiator`.
- Resets from the session schedule, `ResetOnLogon`, `ResetOnLogout` and `ResetSeqNumFlag`.
- Releases before 3.0.2; `master` was read, not built.
- Whether the patch passes QuickFIX/J's tests or can deadlock.
- A resend that reads a `MemoryStore` while senders write it, without a reset: not tried beyond `Reconnect`.
