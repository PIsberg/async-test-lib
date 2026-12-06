# MBassador 1.3.2: an unsubscribed listener keeps receiving every message, and a handler that restores the interrupt flag ends async delivery (HIGH)

Build: `net.engio:mbassador` 1.3.2 (latest on Maven Central), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/mbassador](../probes/mbassador). Agent: `includes=com.example;net.engio.mbassy`, alone and with `fields=true;collections=true`.

Picked for severity: an event bus advertised as thread safe, where a listener that cannot be removed and a bus that stops delivering are both silent.

## Result

| # | Severity | Finding |
|---|---|---|
| 1 | HIGH | After a weakly held listener is collected while a publication is inside a handler, a listener unsubscribed in the meantime is put back. It receives every later message and `unsubscribe` returns false for it. |
| 2 | HIGH | A handler that calls `Thread.currentThread().interrupt()` ends the dispatcher thread that ran it. Once all have ended, async messages queue up and are never delivered. |

| Run | 1.3.2 | Patched |
|---|---|---|
| `Resurrect`: what the unsubscribed listener received | `second, first, third, fourth, fifth` | `second, first` |
| `Resurrect -Dcollect=false` (control) | `second` | not run |
| `Interrupted`: later async messages delivered, dispatchers alive | 0 of 100, 0 | 100 of 100, 2 |
| `Interrupted -Dinterrupt=false` (control) | 100 of 100, 2 | not run |

In the patched `Resurrect` run, `first` was already being delivered when the listener unsubscribed.

## Cause (read, then confirmed by patch)

1. `WeakConcurrentSet`'s iterator removes orphaned entries without checking whether another iterator already did. Removed entries keep their `next` and `predecessor`, so a second unlink writes the old neighbour back. Weak references are the library default.
2. The dispatcher loop in `AbstractSyncAsyncMessageBus` treats any `InterruptedException` from `take()` as shutdown, and user handlers run on that thread.

[patch/bus.py](../probes/mbassador/patch/bus.py) holds both candidate fixes. The three files involved are the same on `master` apart from one enum's visibility.

## Upstream search

Searched bennidi/mbassador for each; no report found. Nothing was filed upstream.

## What held

200,000 `publishAsync` calls, twice, all ended with `isFinished()` true (`Scheduled`), although `markScheduled` is a check-then-act that reads as if it could lose that state.

## async-test-lib

All with `detectAll = true`; the tests assert nothing.

| Test | Agent off | Default | `fields=true;collections=true` | Detection issue |
|---|---|---|---|---|
| `ResurrectTest` | passes; `ExplicitGcDetector` on the probe's `System.gc()` | passes, silent | passes; same GC prompt | [#1965](https://github.com/PIsberg/async-test-lib/issues/1965) |
| `InterruptedTest` | passes, silent | passes, silent | passes; interrupt reports on a different catch, `addAsynchronousPublication`, not on the dispatcher or its death | [#1964](https://github.com/PIsberg/async-test-lib/issues/1964) |

## Running it

```bash
cd async-findings/probes/mbassador
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -cp "$CP" com.example.Resurrect
java -cp "$CP" com.example.Interrupted
mvn -B test                                    # add -Dprobe.agent= to run without the agent
```

## Not verified

- Linux, other JDKs, MBassador's own tests with the patches; the patches under `@AsyncTest`.
- `Resurrect` relies on `System.gc()` collecting the listener; how often this happens in a running service was not measured.
- Filters, enveloped messages, asynchronous handlers and the 2.x work on `master`.
- async-test-lib main.
