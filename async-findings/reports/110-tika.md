# Apache Tika 4.2.0: no defect in a shared facade; default agent prompts on per-call objects

Build: `org.apache.tika:tika-parsers-standard-package` 4.2.0 (pom dependency; latest on Maven Central, lastUpdated 2026-11-23), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/tika](../probes/tika). Agent: `includes=com.example;org.apache.tika`, alone and with `fields=true;collections=true`.

Picked for severity: content detection and parsing of untrusted documents behind one shared `Tika` instance, which its documentation calls thread safe.

## Result

No finding.

| Probe | Setup | Result |
|---|---|---|
| `Facade` | one shared `Tika`; each thread detects and extracts text from 6 in-memory HTML, XML and plain documents and compares with the single-thread answer; 1 thread x 300 | 300 of 300 equal |
| `Facade` | 16 threads x 300 | 4,800 of 4,800 equal, 0 wrong type, 0 exception |
| `Facade` | 64 threads x 300 | 19,200 of 19,200 equal |

## Upstream search

Not done: no defect to compare.

## async-test-lib

`FacadeTest`: 8 workers, 400 rounds, one shared `Tika`, one HTML document; `detectAll = true`; no assertion.

| Agent | Results | Test time | Reported |
|---|---|---|---|
| off | 3,200 of 3,200 correct | 14.2 s | nothing |
| default | 3,200 of 3,200 correct | 16.0 s | atomicity prompts: `SecureContentHandler.maximumDepth`, `outputThreshold`, `maximumCompressionRatio`, `maximumPackageEntryDepth`, `ContentHandlerDecorator.documentLocator` "written by 8 threads with no lock" |
| `fields=true;collections=true` | 3,200 of 3,200 correct | 125.6 s (8.9 times agent off) | atomicity on `MagicDetector.firstByteMatches`, blocking-queue and shared-collection prompts |

The default prompts are on objects each parse creates for itself (read from source: the handler is constructed per call), so they match the false positive already open as #1871; a data point was added there. The fields-mode prompts were not examined. The 8.9 times slowdown is another data point for #1973 (not commented separately). No new issue.

## Running it

```bash
cd async-findings/probes/tika
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dthreads=64 -cp "$CP" com.example.Facade
mvn -B test -Dtest=FacadeTest                   # add -Dprobe.agent= to run without the agent
```

## Not verified

- Office, PDF and archive formats, `AutoDetectParser` with a shared `TikaConfig`, the server and the fork parser, Linux, async-test-lib main.

