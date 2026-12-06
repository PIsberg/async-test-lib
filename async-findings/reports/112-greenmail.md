# GreenMail 2.1.16: no defect in concurrent SMTP delivery or IMAP append and fetch

Build: `com.icegreen:greenmail` 2.1.16 (latest on Maven Central, lastUpdated 2026-12-01), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/greenmail](../probes/greenmail). Agent: `includes=com.example;com.icegreen.greenmail`, alone and with `fields=true;collections=true`.

Picked for severity: an in-process mail server used by test suites to assert on delivery; a lost or duplicated message makes a test pass or fail wrongly.

## Result

No finding.

| Probe | Setup | Result |
|---|---|---|
| `Deliver` | SMTP, threads each send mails to one shared recipient and to a per-thread recipient; 1 thread x 50 | 50 stored, 0 missing, 0 duplicated |
| `Deliver` | 8 threads x 50 | 400 stored, 0 missing, 0 duplicated, no exception |
| `Deliver` | 32 threads x 100 | 3,200 stored, 0 missing, 0 duplicated |
| `Imap` | writers append to one INBOX while readers list and fetch; 1+1 writers and readers x 60 | 60 stored, 657 reader listings, 0 fetch failures |
| `Imap` | 8 writers + 8 readers x 60 | 480 appended and stored, 7,928 listings, 0 failures |
| `Imap` | 24 + 24 x 60 | 1,440 appended and stored, 416,033 listings, 0 failures |

## Upstream search

Not done: no defect to compare.

## async-test-lib

`DeliverTest`: 8 workers, 60 rounds, one `Transport.send` each to one shared recipient; `detectAll = true`; no assertion.

| Agent | Mails sent / stored | Test time | Reported |
|---|---|---|---|
| off | 480 / 480 | 7.1 s | nothing |
| default | 480 / 480 | 4.6 s | nothing |
| `fields=true;collections=true` | 480 / 480 | 4.7 s | nothing |

No finding to detect, so nothing was missed. Silence on all three is consistent with the plain results. Main was not run.

## Running it

```bash
cd async-findings/probes/greenmail
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dthreads=32 -Dper=100 -cp "$CP" com.example.Deliver
java -Dwriters=24 -Dreaders=24 -cp "$CP" com.example.Imap
mvn -B test -Dtest=DeliverTest                  # add -Dprobe.agent= to run without the agent
```

## Not verified

- POP3, delete and expunge under load, `GreenMailRule` or the JUnit 5 extension, SMTPS and IMAPS, message size limits, Linux, async-test-lib main.

