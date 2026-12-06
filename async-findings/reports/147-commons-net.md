# Apache Commons Net 3.13.0: no defect in FTP, SMTP or Telnet under concurrency; fields=true makes a Telnet read 25x to 400x slower

Build: `commons-net:commons-net` 3.13.0 (latest on Maven Central, lastUpdated 2026-03-18) against Apache FtpServer 1.2.1 and GreenMail 2.1.16 (embedded servers) and a plain `ServerSocket` for Telnet, async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/commons-net](../probes/commons-net). Agent: `includes=com.example;org.apache.commons.net`, alone and with `fields=true;collections=true`.

Picked for severity: the client behind many file-transfer and mail integrations; a wrong listing, a reply read by the wrong command or a truncated download is silent.

## Result

No defect. Every client in every probe was its own instance (the library documents `FTPClient` as not thread-safe); what was shared is the static state (`FTPClientConfig`, `MLSxEntryParser`, `FTPTimestampParserImpl` formats) and the `CopyStreamAdapter` listener.

| Probe | Setup | Result |
|---|---|---|
| `Ftp list` | 1 client x 5 | 5 of 5 equal |
| `Ftp list` | 8 clients x 30 rounds of `listFiles` (LIST parser, timestamps), `mlistDir` (MLSD), `mdtmCalendar` | 240 of 240 equal to the first client's listing and mtime |
| `Ftp abort` | 1 client x 10: read 64 KB of a 32 MB download, `abort()` before closing the stream | one `SocketTimeoutException` after 30 s: FtpServer does not answer ABOR while it is blocked writing (server side; NET-419 is the open upstream issue on `abort` usage) |
| `Ftp abort` | 1 client x 10, 8 clients x 15, stream closed first, then `abort()`, `completePendingCommand()`, `PWD` | 130 of 130 `PWD` replies in step (code 257), 0 desynchronised; `abort()` returned false each time (the 426 of the cut transfer) |
| `Ftp keepalive` | `setControlKeepAliveTimeout` 1 s, 16 MB download into a 50 ms-per-write sink (253 s) | download complete, next `PWD` got its own reply (257) |
| `Ftp interrupt` | download into a slow sink, `Thread.interrupt()` after 300 ms, 3 trials | 3 of 3 ended with `CopyStreamException` caused by the sink's `InterruptedIOException`, interrupt flag still set |
| `Ftp disconnect` | download into a slow sink, another thread calls `disconnect()` after 300 ms, 3 trials (2 MB) | the data transfer keeps running; the downloader then threw `NullPointerException ... "this._controlInput_" is null` from `completePendingCommand` 3 of 3. Not claimed: the class documents no thread safety and a command after `disconnect()` gives the same NPE in one thread (NET-59 and NET-168 are the closed ancestors) |
| `Smtp` | 1 client x 5 | 5 of 5 |
| `Smtp` | 16 `SMTPClient` x 100 messages, each tagged, to GreenMail | 1,600 received, 0 duplicates, 0 wrong bodies, 0 failed sends |
| `Tel` | server writes a burst of 65,536 bytes at accept; 1 x 20, 32 x 300, 256 x 100 `TelnetClient` read to EOF | 9,620 of 9,620 and 23,857 of 23,857 complete (1,743 `ConnectException` from the listener backlog at 256 threads: OS limit), 0 short reads |
| `TelClose` | reader blocked in the Telnet input stream, another thread `disconnect()`, 100 trials | 100 of 100 returned EOF within 5 s, 0 hangs |
| `TelClose` | same, reader interrupted instead, 100 trials | 100 of 100 `InterruptedIOException` within 5 s, 0 hangs; the interrupt flag was restored in 99 (the 1 other is a race in the probe: it read the flag before the thread wrote it; fixed in the code, not rerun) |

Read, and not provoked: `TelnetInputStream.start()` calls `thread.start()` and only then sets `threaded = true`, while its queue holds 2,049 chars and `processChar` throws `IllegalStateException("Queue is full!")` (swallowed by `run()` as stream closed) when full and not yet `threaded`. A server writing more than 2,048 bytes at accept, 33,900 connections, did not lose a byte; the window is a few instructions. NET-456 is the closed upstream ancestor. All 7 `catch (InterruptedException)` blocks in the library (all in `TelnetInputStream`) restore the flag or rethrow: no bare catch (grep of the 3.13.0 sources jar).

## Upstream search

Public JIRA (read-only): nothing open on the paths above. NET-419 (open) concerns `abort()` usage. NET-59, NET-168, NET-596 (closed) are the NPE after disconnect; NET-362, NET-456, NET-145 (closed) are earlier `TelnetInputStream` threading fixes.

## async-test-lib

`FtpTest`: 8 workers, 60 rounds, each worker its own `FTPClient` with one shared `CopyStreamAdapter`: store 32 KB, list, `mdtm`, retrieve, compare; `detectAll = true`; no assertion. `TelnetTest`: 8 workers, 100 rounds, a `TelnetClient` reading a 16 KB burst to EOF.

| Agent | FtpTest | TelnetTest | Reported |
|---|---|---|---|
| off | 480 of 480 equal, 31 s | 800 of 800 complete, 1.7 s | nothing |
| default | 480 of 480, listener saw all 31,457,280 bytes, 24.6 s | 800 of 800, 2.3 s | `AtomicityValidator` PROMPT: `FTPTimestampParserImpl.serverTimeZone` (mixed compound and TOCTOU on 8 threads), `FTPFile.size`, `SocketClient.defaultPort` (unordered writes). All are fields of per-call objects (one parser, one `FTPFile`, one client per worker): the shape of #1871 |
| `fields=true;collections=true` | 480 of 480, 52 s | 368 of 800 then `RoundTimeoutError` at 250 s (46 of 100 rounds), thread dump says "No circular deadlocks detected, but test timed out" | `AtomicityValidator` PROMPT on `TelnetInputStream.threaded` and `TelnetInputStream.closed` (per-call object again) |

The `fields=true` timeout is slowness, not a hang: the same Telnet read alone (`Tel`, 1 thread, 16 KB burst, 10 connects) takes 718 ms per connect with `fields=true;collections=true` against 29 ms agent off (about 25x; with 8 workers 368 reads in 250 s against 800 in 1.7 s, about 400x). `TelnetInputStream.read` and `processChar` touch the volatile `isClosed` and `threaded` and `bytesAvailable` once per char. Comment drafted on #1973 (the same shape as #1798 and #1729). No library finding was missed: there was no defect to find.

## Running it

```bash
cd async-findings/probes/commons-net
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dmode=list -Dthreads=8 -Dper=30 -cp "$CP" com.example.Ftp      # also abort (-DcloseFirst=true), keepalive, disconnect, interrupt
java -Dthreads=32 -Dper=300 -cp "$CP" com.example.Tel
java -Dper=100 [-Dinterrupt=true] -cp "$CP" com.example.TelClose
java -Dthreads=16 -Dper=100 -cp "$CP" com.example.Smtp
mvn -B test                                      # add -Dprobe.agent= to run without the agent
```

## Not verified

- `abort()` called from a second thread while a transfer runs (FtpServer does not answer ABOR mid-transfer, so the answer would be the server's), FTPS and TLS, active mode, IMAP, POP3, NNTP, NTP, `SubnetUtils` (read: its statics are final patterns), a real telnet server with option negotiation, Linux, async-test-lib main.
- The `TelnetInputStream.start()` ordering above was read and stressed, not forced with a delay.
