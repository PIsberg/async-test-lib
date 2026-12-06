# Apache FtpServer 1.2.1: no defect in concurrent store and retrieve

Build: `org.apache.ftpserver:ftpserver-core` 1.2.1 (latest on Maven Central, lastUpdated 2025-02-01) with `commons-net` 3.13.0 as the client, async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/ftpserver](../probes/ftpserver). Agent: `includes=com.example;org.apache.ftpserver;org.apache.mina`, alone and with `fields=true;collections=true`.

Picked for severity: a file server writing client uploads to a shared directory; a corrupted upload is silent.

## Result

No finding. Data integrity held; the two failure kinds seen are configuration and OS limits.

| Probe | Setup | Result |
|---|---|---|
| `Transfer` | 1 client x 10 files of 64 KB, store then retrieve, bytes compared | 10 of 10 equal |
| `Transfer` | 8 clients x 20 files | 160 of 160 equal |
| `Transfer` | 32 clients x 10 files, default `ConnectionConfig` | 150 equal, 17 clients ended by `FTPConnectionClosedException: 421 Server closed connection` (the default `maxLogins` is 10: configuration, not a defect) |
| `Transfer` | 32 clients x 10, `maxLogins` 1,000 | 320 of 320 equal |
| `Transfer` | 64 clients x 5 | 265 equal, 11 `ConnectException: Connection refused` (listener backlog on a burst of 64 connects; OS limit) |
| `Transfer` | 16 clients x 40 files of 512 KB | 640 of 640 equal |

## Upstream search

Not done: no defect to compare.

## async-test-lib

`TransferTest`: 8 workers, 60 rounds, each worker connects, stores and retrieves one 32 KB file against one embedded server; `detectAll = true`; no assertion.

| Agent | Round trips equal | Test time | Reported |
|---|---|---|---|
| off | 480 of 480 | 8.3 s | nothing |
| default | 480 of 480 | 5.3 s | nothing |
| `fields=true;collections=true` | 480 of 480 | 11.0 s | nothing |

Silence in all three agrees with the plain results. Main was not run.

## Running it

```bash
cd async-findings/probes/ftpserver
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dthreads=32 -Dper=10 -cp "$CP" com.example.Transfer
mvn -B test -Dtest=TransferTest                 # add -Dprobe.agent= to run without the agent
```

## Not verified

- Concurrent writes to one file name, rename and delete races, active mode, TLS, the property-file user manager, Linux, async-test-lib main.

