# sshj 0.41.2: rekey() during a transfer deadlocks the connection for 30 s and fails it (MEDIUM)

Build: `com.hierynomus:sshj` 0.41.2 (latest on Maven Central), server Apache MINA SSHD 2.20.1 (latest 2.x; 3.0.0-M7 is a milestone), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores, loopback. Probe: [probes/sshj](../probes/sshj). Agent: `includes=com.example;net.schmizz;com.hierynomus`, alone and with `fields=true;collections=true`.

Picked for severity: the common Java SSH and SFTP client; a failed transfer is lost work. Rated MEDIUM, not HIGH, because only a client-initiated key exchange triggers it (`SSHClient.rekey()`, or `useCompression()` on a connected client). A key exchange the server starts did not trigger it.

## Result

| # | Severity | Finding |
|---|---|---|
| 1 | MEDIUM | While a thread reads channel data and another calls `rekey()`, the SFTP packet reader holds the `ChannelInputStream` lock while it sends a window adjust. That send waits for the key exchange; the transport reader needs the lock to deliver data before it can finish the exchange. Both wait until the 30 s timeout, and the transfer fails with `Timeout expired: 30000 MILLISECONDS`. |

| `Rekey`: 16 MB SFTP download with read-ahead, `rekey()` up to 20 times from a second thread | 3.13 (sshj 0.41.2) | Patched |
|---|---|---|
| 4 runs of up to 10 trials, each stopped at the third failure | 12 of 19 trials failed, each after 30 s | 20 of 20 complete (two runs) |
| control: no `rekey()` calls | 20 of 20 complete | not run |
| `UploadRekey`: 8 MB upload, `rekey()` 20 times | 1 of 27 trials failed | 10 of 10 complete |

Server-initiated key exchanges did not trigger it: 8 threads uploading 8 MB each through one connection, with the server rekeying every 1 MB (54 exchanges), completed 8 of 8 files intact in 1.9 s and 2.0 s, longest write 37 ms (two runs), and a single thread did 9 and 21 exchanges cleanly (`Parallel`, `Upload`).

## Cause (read, confirmed by thread dump and patch)

Thread dump during a stalled trial:

- `sshj-PacketReader`: in `ChannelInputStream.read`, holding its `lock`, calls `checkWindow` then `Transport.write`, which waits in `KeyExchanger.waitForDone`.
- `sshj-Reader` (transport): blocked in `ChannelInputStream.receive` on that same `lock`, so it cannot handle the server's KEXINIT or NEWKEYS.
- the caller of `rekey()`: waits in `startKex` for the same event.

`Transport.write` releases the write lock while waiting (the event shares it), so the wait itself is correct; the problem is calling it with another lock held that the reader needs. [patch/sshj.py](../probes/sshj/patch/sshj.py) computes the adjustment and expands the local window under the lock, and sends after releasing it. The `receive` path with `autoExpand` writes from the reader thread itself; it was read, not run.

## Upstream search

GitHub issue search in `hierynomus/sshj` for rekey deadlock, rekey timeout, `checkWindow` and `ChannelInputStream` deadlock found no match. #952 ("timeout expired in download file", 0.38.0) reports a 30 s `TransportException` after `useCompression()`, which calls `rekey()`; I did not check whether it is the same cause. Nothing was filed upstream.

Reported upstream on 2026-12-07 as [hierynomus/sshj#1090](https://github.com/hierynomus/sshj/issues/1090), see [the upstream reports list](../upstream-reports.md).

## What held

Server-initiated rekeys under 8 concurrent SFTP writers (above), and `Transport.write` ordering around a key exchange: 150 writers waited for a key exchange in one run, the longest 19 ms, and every file arrived intact.

## async-test-lib

`RekeyTest`: one worker downloads, the other calls `rekey()`; `detectAll = true`; no assertion; 8 rounds.

| Agent | Downloads complete / failed | Reported | Detection issue |
|---|---|---|---|
| off | 4 / 4 | nothing | [#1972](https://github.com/PIsberg/async-test-lib/issues/1972) |
| default | 4 / 4 | atomicity prompt on `ChachaPolyCipher.sequenceNumber` (not examined) | [#1972](https://github.com/PIsberg/async-test-lib/issues/1972) |
| `fields=true;collections=true` | 2 / 6 | `LockLeakDetector` (PROMPT): five holds of 30,001 to 30,013 ms; atomicity prompts on `Buffer.rpos` | [#1972](https://github.com/PIsberg/async-test-lib/issues/1972) |

The lock leak report is the symptom, true, but names neither the waiter nor the cycle. Main was not run.

## Running it

```bash
cd async-findings/probes/sshj
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -cp "$CP" com.example.Rekey                  # -Drekeys=0 is the control; each failed trial takes 30 s
java -cp "$CP" com.example.UploadRekey
java -cp "$CP" com.example.Parallel               # server-initiated rekeys, held
mvn -B test -Dtest=RekeyTest                      # add -Dprobe.agent= to run without the agent
```

## Not verified

- Linux, other JDKs, a real OpenSSH server (the server is MINA SSHD), sshj's own tests with the patch.
- `exec` and port-forward channels, which read through the same `ChannelInputStream`; the `autoExpand` path; `useCompression()` on a connected client.
- Whether the `ChachaPolyCipher.sequenceNumber` prompt is real.
- async-test-lib main.

