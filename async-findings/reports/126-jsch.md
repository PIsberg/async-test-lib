# JSch 2.28.9: no defect under concurrency; two bare interrupt catches read

Build: `com.github.mwiede:jsch` 2.28.9 (latest on Maven Central, lastUpdated 2026-12-02) against Apache SSHD 2.20.1 (embedded server), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/jsch](../probes/jsch). Agent: `includes=com.example;com.jcraft.jsch`, alone and with `fields=true;collections=true`.

Picked for severity: the SSH client behind many build and deployment tools; one `Session` is shared by many channels, and a mixed-up channel returns another command's output or another file's bytes.

## Result

No defect. The embedded server echoes `ok:<command>` for exec and serves SFTP from a temp directory.

| Probe | Setup | Result |
|---|---|---|
| `Exec` | 1 thread x 30 | 30 of 30 |
| `Exec` | 8 threads x 300 exec channels on ONE shared session | 2,400 of 2,400 replies carried their own command |
| `Exec` | 8 threads x 100, one session each | 800 of 800 |
| `Exec` | 32 threads x 100, one shared session | 3,200 of 3,200 |
| `Sftp` | 1 thread x 5 files of 256 KB | 5 of 5 equal |
| `Sftp` | 8 threads x 40 files of 256 KB over one shared session, put then get | 320 of 320 equal |
| `Sftp` | 16 threads x 20 files of 1 MB | 320 of 320 equal |

Read, not run: `Session.write` (line 1888) and `Channel.sendChannelOpen` (line 821) in 2.28.9 each have `catch (InterruptedException e) { }` with nothing in the body, so a thread interrupted while opening a channel or writing during key exchange loses the interrupt. Low severity; I did not try to provoke a visible failure and nothing is filed upstream.

## Upstream search

Not done.

## async-test-lib

`ExecTest`: 8 workers, 200 rounds, exec channels on one shared session against the embedded server; `detectAll = true`.

| Agent | Replies right | Test time | Reported |
|---|---|---|---|
| off | 1,600 of 1,600 | 33.9 s | nothing |
| default | 1,600 of 1,600 | 8.7 s | `AtomicityValidator` PROMPT on `Channel.session` (each channel object is per call) |
| `fields=true;collections=true` | 1,600 of 1,600 | 11.4 s | `InterruptMonitor` and `InterruptSwallowingDetector`, both FACT, naming `Session.write:1888` and `Channel.sendChannelOpen:821`, the two catches above |

The library found the two bare catches under `fields=true`. The default agent did not report them for the same run. I did not check whether that is by design (the changelog says the interrupt weaver feeds a preset), so I filed no issue. The `Channel.session` prompt is the per-call-object shape of #1871; no comment added. A stack trace `Executor has been shut down` at the end of each run comes from stopping the embedded server and also appears with the agent off. Main was not run.

## Running it

```bash
cd async-findings/probes/jsch
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dthreads=8 -Dper=300 -cp "$CP" com.example.Exec
java -Dthreads=8 -Dper=40 -cp "$CP" com.example.Sftp
mvn -B test -Dtest=ExecTest                     # add -Dprobe.agent= to run without the agent
```

## Not verified

- Why the default agent does not report the interrupt catches, port forwarding, key exchange under load, a different server (OpenSSH), Linux, async-test-lib main.

