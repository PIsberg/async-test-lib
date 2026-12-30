# Logging conventions

> Part of the [architecture documentation](../ARCHITECTURE.md). The short version, the rules you
> cannot break without breaking a test, is invariants 8 and 9 in the root
> [CLAUDE.md](../../CLAUDE.md#invariants). This page is the reasoning and the full style.

This library runs inside somebody else's test suite, so its output is somebody else's build log.
That constraint drives everything below.

## Two channels, two budgets

**The report and the assertion messages are the user-facing channel.** A developer reads those when
a test fails; they are the product. Detector findings belong here and nowhere else.

**SLF4J is the diagnostic channel.** `INFO` stays scarce and bounded per test run — a suite with
2,000 `@AsyncTest` methods must not produce 2,000 lines nobody asked for. `DEBUG` is the narrative
and it is free to be generous, because it is off unless someone turns it on.

Severity has a fixed meaning:

| Level | Means |
|-------|-------|
| `ERROR` | A human must act |
| `WARN` | Degraded but handled |
| `INFO` | Bounded per test run |
| `DEBUG` | The narrative; off by default |

A detector finding is neither `WARN` nor `ERROR`. It is a finding, and it belongs in the report.

## Write events, not positions

Use `domain.event key=value key=value` — one event per line, lower-case dotted names
(`runner.config`, `runner.round.start`, `runner.round.done`).

Every event inside a run carries `test=`, so one `grep` gives you one test's story out of a parallel
suite. Without it, interleaved output from concurrent forks is unreadable.

Log the decision and the values behind it:

```
runner.config test=… threads=8 multiplier=2.0 effectiveTimeoutMs=10000 detectors=12 selection=ESSENTIALS
```

answers "why did this behave differently on CI?" in one line. `detectors` and `selection` say which
detectors looked: since 1.13.0 a bare `@AsyncTest` runs the 12 in `ESSENTIALS` where 1.12 ran all
146, and a run that passes says nothing else about it (#956). `selection` is `all`, the name of the
preset whose set the run's selection equals, or `custom`, read from the resolved set rather than the
annotation. `runner.config` is DEBUG, so the first run in a JVM that leaves any detector out also
logs the same count once at INFO, as `runner.selection.partial` ([the once-per-JVM events](../agent/diagnostics.md)). `entering execute()` answers nothing —
it records a position in the code, which the stack trace already had.

The replay seed belongs in the narrative on every round. It is the reproduction handle for a failure
that only happens sometimes, and it is worthless if it is only printed on the failing round.
`runner.config` carries `runSeed=`, the seed the rounds' seeds are drawn from (0 when `replaySeed` pins
them), which is what a check that fails after the run has to repeat it with (#2106). Under
`controlledSchedule = true` each round also logs `runner.schedule.round` with its seed, the points
reached, `escapes=`, `fallbacks=` (grants made while every ready worker waited on a held lock) and
`outside=` (work of the run that started on a thread the round does not control, #2297), because
whether the seed replays the round's interleaving depends on the first and the last of those, and `runner.config` says `schedule=controlled`, `schedule=perturbed` (`perturb = true`) or
`schedule=os`, or `schedule=serial` under `-Dasynctest.serialBodies=true` (#1708), followed by `scheduleDepth=` (0 without a controlled schedule). It also says `interrupts=injected` under `injectInterrupts = true`, or
`interrupts=off`, and such a run logs `runner.interrupt` once per round that opened an injection with `target=` (the worker slot
the seed drew), `delivered=` and `site=` (the wait the interrupt reached, or `none`), so a run that
passed shows which waits were checked (#2079).

The rounds of `uninstrumentedRounds` log `runner.uninstrumented.start` at DEBUG with `rounds=`, `classes=` (how many
got their own bytes back) and `takeOutMs=`, then `runner.round.start` and `runner.round.done` as the others do, counted on
from them. Rounds a test asked for and did not get log `runner.uninstrumented.skipped` with `reason=`: at WARN when other runs
did not end in time or the agent cannot take its code out, at DEBUG when the run was a control run or one inside another (#2334).
`UninstrumentedRoundsTest` pins both events.

## Cost

Guard with `log.isDebugEnabled()` whenever the arguments cost anything to assemble. Never build a
string for a level that is off. This matters more here than in most libraries: the log statements
sit inside the hot loop of an N×M contention engine, and a wasted `StringBuilder` per access is a
measurable perturbation of the thing being measured.

## A log event asserted in a test is a contract

`ConcurrencyRunnerLogContractTest` pins the `runner.config` event and its field names. Renaming one
is a breaking change, not a cleanup — downstream CI dashboards parse these.

When you fix a bug, add the `DEBUG` line that would have made it obvious in one read, and keep it.
The line that would have saved you an hour is worth more than the one you thought to write in
advance.

## Further reading

*Vibe Architecture*, Chapter 6b, "The Log Is a Feedback Loop".
