# JeroMQ 0.6.0: a failed inproc bind takes the address from its owner, and ZContext.close() hangs forever if sockets are being created (HIGH)

Build: `org.zeromq:jeromq` 0.6.0 (latest release on Maven Central), async-test-lib and async-test-agent 1.15.0, plus main at c6ce35e1e built into a separate local repository, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/jeromq](../probes/jeromq). Agent: `includes=com.example;zmq;org.zeromq`, alone and with `fields=true;collections=true`.

Picked for severity: a messaging library whose context is shared across threads by design.

## Result

| # | Severity | Finding |
|---|---|---|
| 1 | HIGH | `bind` on an inproc address that is already bound returns false, and the address now belongs to the socket that failed. |
| 2 | HIGH | `ZContext.close()` never returns when another thread creates a socket from the context while it closes. |

| Run | 0.6.0 | Patched |
|---|---|---|
| `Bind`: one message after a refused second bind | received by the socket whose bind failed | received by the owner |
| `Bind`: after closing the failed socket, a new client sends | owner receives nothing | owner receives it |
| `Bind -Dtransport=tcp` (control) | owner receives both | not run |
| `Teardown`, 4 workers | `close()` blocked in the first or second trial, 6 of 6 runs | 2,000 of 2,000 closes returned |
| `Teardown -Dworkers=16` | not run | 1,119 of 1,119 returned |
| `Teardown -Dworkers=1` | blocked in the second trial | not run |
| `Teardown -DjoinFirst=true` (control, 60 s) | 407 of 407 returned | not run |

## Cause (read, then confirmed by patch)

1. `Ctx.registerEndpoint` runs `inserted = endpoints.put(addr, endpoint); return inserted == null;`, so the refusal comes after the overwrite. Closing the loser then unregisters the address. [patch/register_once.py](../probes/jeromq/patch/register_once.py) uses `putIfAbsent`.
2. `ZContext.destroy` closes the sockets it iterates, calls `sockets.clear()`, then `context.term()`. `createSocket` takes no lock, so a socket can be added or created after the pass and before termination starts. Nobody closes it, and `term()` waits for it in `zmq.Ctx.terminate`. In one hung run the context still listed 8 sockets. [patch/close_gate.py](../probes/jeromq/patch/close_gate.py) makes creation and closing exclude each other.

Both are the same on `master` (`jeromq-core`, by reading).

## Upstream search

Searched zeromq/jeromq for the bind overwrite and for close hangs. No report of finding 1 was found. [#582](https://github.com/zeromq/jeromq/issues/582) (closed, "ZContext.destroy() irregularly hangs") shows a similar symptom; whether it has this cause is not established. Nothing was filed upstream.

Reported upstream on 2026-12-07 as [zeromq/jeromq#1029](https://github.com/zeromq/jeromq/issues/1029), see [the upstream reports list](../upstream-reports.md).

## What held

A tcp bind conflict leaves the owner in place. Closing after the workers have stopped returned every time.

## async-test-lib

All with `detectAll = true`.

| Test | Agent off | Default | `fields=true;collections=true` | Detection issue |
|---|---|---|---|---|
| `ClaimTest` (finding 1, no assertion) | passes, 80 of 80 messages to the wrong socket | passes, same; reports `Errno.set` (shape of #1871) | passes, same; reports `Ctx.slots`, `newSetFromMap` sets (fixed on main, #1690) and the live ZeroMQ threads | [#1959](https://github.com/PIsberg/async-test-lib/issues/1959) |
| `TeardownTest` (finding 2) | fails by round timeout, trace names `ZContext.destroy` and `Ctx.terminate` | same | same | none needed: detected |
| `SelectTest` (control) | fails by timeout, calls the sleeping thread a livelock candidate | same | not run | false diagnosis: [#1960](https://github.com/PIsberg/async-test-lib/issues/1960) |

On main, `ClaimTest` still passes (default and fields runs) and `SelectTest` prints the same livelock line. The main fields run of `ClaimTest` also reports the `iothread` and `reaper` threads as `VERDICT` thread leaks, although the static context is closed in `@AfterAll`; no issue was filed for that.

## Running it

```bash
cd async-findings/probes/jeromq
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -cp "$CP" com.example.Bind
java -cp "$CP" com.example.Teardown
mvn -B test -Dtest=ClaimTest                  # add -Dprobe.agent= to run without the agent
```

## Not verified

- Linux and other JDKs.
- The patches under `@AsyncTest`; upstream's own test suite with the patches.
- Shadow contexts, `ZProxy`, `ZActor`, reconnects and CURVE were not examined.
