# zipkin-reporter 3.5.3: no defect; close() and flush() drop spans by design

Build: `io.zipkin.reporter2:zipkin-reporter` 3.5.3 (latest on Maven Central, lastUpdated 2026-03-24) with `io.zipkin.zipkin2:zipkin` 3.6.1, async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/zipkin-reporter](../probes/zipkin-reporter). Agent: `includes=com.example;zipkin2;io.zipkin`, alone and with `fields=true;collections=true`.

Picked for severity: the span reporter behind Brave and Spring Cloud Sleuth; the same shape (queue, drain thread, `close()`) as the jboss-logmanager `AsyncHandler` defect of iteration 115.

## Result

No defect. The numbers that looked like loss are documented behaviour.

| Probe | Setup | Result |
|---|---|---|
| `Report` close | 1 thread x 3,000 spans, in-memory sender, `close()` straight after | 0 of 3,000 delivered |
| `Report` close | 16 threads x 3,000; 48 x 2,000 | 5,295 of 48,000; 7,575 of 96,000 delivered |
| `Report` flush then close | 16 x 3,000, sender delay 0 and 20 ms | 19,414 and 18,638 of 48,000 delivered |
| `ReportTest` (async-test-lib), no `close`, 3 s wait | 8 workers x 3,000 rounds | 24,000 of 24,000 delivered and distinct, all three agent settings |

Read in `AsyncReporter` (3.5.3 sources): `close()` waits for in-flight spans, then `pending.clear()` and logs `Dropped N spans due to AsyncReporter.close()` at WARNING (and counts them in `spansDropped`); `flush()` builds and sends one message of at most `messageMaxBytes`, not the whole queue. So the loss needs a `close()` or one `flush()` over a deep queue, announces itself in the log, and a reporter left running delivers everything. Upstream issue #29 (closed) is the question about flush. Nothing to report, nothing filed.

## async-test-lib

`ReportTest`: 8 workers, 3,000 rounds, one shared `AsyncReporter`; `detectAll = true`; no assertion.

| Agent | Delivered | Test time | Reported |
|---|---|---|---|
| off | 24,000 of 24,000 | 30.9 s | nothing |
| default | 24,000 of 24,000 | 26.8 s | nothing |
| `fields=true;collections=true` | 24,000 of 24,000 | 64.4 s (2.1 times agent off) | `ThreadLeakDetector` VERDICT (the reporter's flusher thread, still running at test end by design), interrupt prompts at `CountBoundedQueue.drainTo:87` (not examined) |

No defect, nothing missed. The `ThreadLeakDetector` finding is a live flusher thread of a deliberately long-lived reporter, so it reads as a false positive for this shape; I did not file it (one case, not minimised). Main was not run.

## Running it

```bash
cd async-findings/probes/zipkin-reporter
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dend=close -cp "$CP" com.example.Report
java -Dend=flush -cp "$CP" com.example.Report
mvn -B test -Dtest=ReportTest                   # add -Dprobe.agent= to run without the agent
```

## Not verified

- The sender-side retry, `ByteBoundedQueue` (`queuedMaxBytes`), Brave `SpanHandler` and `ZipkinSpanHandler` end to end, URL and Kafka senders, Linux, async-test-lib main.

