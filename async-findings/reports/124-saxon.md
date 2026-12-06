# Saxon-HE 13.1: no defect; the agent cost 3.2 times and fails the test at fields=true

Build: `net.sf.saxon:Saxon-HE` 13.1 (latest on Maven Central, lastUpdated 2026-10-15), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/saxon](../probes/saxon). Agent: `includes=com.example;net.sf.saxon`, alone and with `fields=true;collections=true`.

Picked for severity: one `Processor` and compiled `XsltExecutable` are documented as shareable across threads; a race in them would give one request another request's output.

## Result

No library defect. Stylesheet with a parameter, a key, an XSLT 3.0 function and `generate-id`; each thread transforms its own document and the text is compared with the expected string; an `XPathExecutable` over the same document is compared too.

| Probe | Setup | Result |
|---|---|---|
| `Xslt` | 1 thread x 200 | 200 of 200 equal (the expectation itself is right) |
| `Xslt` | 16 threads x 3,000 | 48,000 of 48,000 equal, XPath 0 wrong, 0 exceptions |
| `Xslt` | 48 threads x 3,000 | 144,000 of 144,000 equal, XPath 0 wrong |

## Upstream search

Not done: no defect to compare.

## async-test-lib

`XsltTest`: 8 workers, 3,000 rounds, one shared `XsltExecutable`, a stylesheet parameter per round; `detectAll = true`, `timeoutMs = 250000`.

| Agent | Output correct | Test time | Result |
|---|---|---|---|
| off | 24,000 of 24,000 | 42.2 s | passes, nothing reported |
| default | 24,000 of 24,000 | 135.8 s (3.2 times) | passes; `AtomicityValidator` PROMPT on per-transform Saxon objects (`PipelineConfiguration.parseOptions`, `XPathContextMinor.currentIterator`, `AbstractOutputter.systemId`, `XPathContextMajor.currentMode`) |
| `fields=true;collections=true` | 23,552 correct of 23,552 run | out of budget at 250 s, 2,944 of 3,000 rounds | FAILS with `RoundTimeoutError` (over 5.9 times), plus a shared-collection prompt |

The prompts sit on per-call objects while every output was correct, the shape of #1871 (data point added). The slowdown is the shape of #1973 (data point added): the default agent already costs 3.2 times here, and the fields run turns a passing test into a failure. Not profiled; main was not run. No new issue.

## Running it

```bash
cd async-findings/probes/saxon
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dthreads=48 -cp "$CP" com.example.Xslt
mvn -B test -Dtest=XsltTest                     # add -Dprobe.agent= to run without the agent
```

## Not verified

- Schema-aware (EE) features, XQuery, `Processor` reconfiguration while running, document-pool sharing between threads, Linux, async-test-lib main.

