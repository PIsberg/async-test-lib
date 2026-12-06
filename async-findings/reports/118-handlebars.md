# Handlebars.java 4.5.8: no defect in shared compile and render

Build: `com.github.jknack:handlebars` 4.5.8 (latest on Maven Central, lastUpdated 2026-10-28), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/handlebars](../probes/handlebars). Agent: `includes=com.example;com.github.jknack.handlebars`, alone and with `fields=true;collections=true`.

Picked for severity: one `Handlebars` instance with a template cache is shared by every request thread of a web application; a cache race renders one user another template.

## Result

No finding. Every render matched its expected text (`T<name>-v<n>:<name>:P:<NAME>`: template name, partial, helper).

| Probe | Setup | Result |
|---|---|---|
| `Render` `cache=none` | 1 thread x 300 | 300 of 300 |
| `Render` `HighConcurrencyTemplateCache` | 16 threads x 3,000 over 30 templates | 48,000 of 48,000, no exception |
| `Render` `ConcurrentMapTemplateCache` | 16 x 3,000 | 48,000 of 48,000 |
| `Render` both caches with `reload=true`, a thread bumping template versions every millisecond | 16 x 3,000 | 48,000 of 48,000 each |
| `Render` `cache=none` | 32 x 3,000 | 96,000 of 96,000 |

First run: every render failed with `infinite loop detected, partial p` because my in-memory loader gave the partial the same body as every template (probe error, fixed).

## Upstream search

Not done: no defect to compare.

## async-test-lib

`RenderTest`: 8 workers, 3,000 rounds, one shared `Handlebars` with `HighConcurrencyTemplateCache`, 30 templates; `detectAll = true`; no assertion.

| Agent | Output correct | Test time | Reported |
|---|---|---|---|
| off | 24,000 of 24,000 | 34.2 s | `AtomicNonAtomicUpdateDetector` on my own test counter (`ok.get()` then `ok.incrementAndGet()`; correct, a test artifact) |
| default | 24,000 of 24,000 | 37.8 s | atomicity prompts on shaded ANTLR objects (`CommonToken.line`, `Parser.tokenStream`, `ATNConfigSet.readonly`) built per parse, not examined |
| `fields=true;collections=true` | 24,000 of 24,000 | 66.6 s (1.9 times agent off) | the same test counter, `NonAtomicConcurrentMapUpdateDetector` on a `ConcurrentHashMap` get-then-put keyed by `ImmutableCollections$Map1` (not examined), shared-collection prompt |

The agent-off report is the detector working on test code. The per-parse ANTLR prompts have the shape of #1871; no comment added (not minimised). Main was not run.

## Running it

```bash
cd async-findings/probes/handlebars
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dcache=high -Dreload=true -cp "$CP" com.example.Render
mvn -B test -Dtest=RenderTest                   # add -Dprobe.agent= to run without the agent
```

## Not verified

- File and classpath loaders, `Jackson` and `Map` value resolvers, custom helpers with state, the Guava cache, Linux, async-test-lib main.

