# What CI runs for a change

Part of the [Quality Gates guide](../QUALITY_GATES.md).

## What the E2E check actually covers

`E2E Tests` is a summary job, not a test run — it reads the four `needs.*.result` values from
`e2e-tests.yml` and fails if any is `failure` or `cancelled`. It exists so there is one stable
required check whose name does not change with which legs ran. Seeing it pass in three seconds is
it working, not it skipping.

Underneath, which legs run depends on the event:

| Leg | Runs on | Notes |
|---|---|---|
| Consumer Fixture (JDK 21, 25, 26, 27) | every PR and push | Resolves the built artifact from a local repo and drives it through the public API only, one `@AsyncTest` fixture per `DetectorType` |
| Examples Shard (PR) | PRs that change `examples/**` **or** library sources | See below |
| Examples Reactor | push to `main`/`develop`, and nightly | All 181 example projects, four shards |
| Examples on JDK 25 | every PR and push, and nightly | The examples that carry a JDK 24+ profile, which the JDK 21 legs above never activate: example 116's real-`Gatherer` test (#893). Fails if that test did not run |

**The PR filter used to ask the wrong question.** It watched `examples/**` only, so it answered
"did you edit an example?" when what matters is "could you have broken the examples?", and the
181 examples all consume the built artifact. A library-only PR therefore ran zero of them and went
green, with any breakage surfacing after merge or overnight.

`examples-detect` now also watches `async-test-*/src/main/**` and the root build files. A library
change runs a deterministic every-4th sample, 43 of the 181 examples, rather than the full
reactor: enough to catch a systemic break at PR time, cheap enough to afford on every library PR.
A PR that changes both gets the union, deduplicated. `gradle-tests.yml` mirrors this exactly.

The sample is a sample, not coverage. The full reactor on push and nightly is still what proves
all 181 examples build; this only moves discovery of the common failure earlier.

## What a docs-only change runs

Five workflows carry no required status context and cannot be affected by prose, pictures or an
issue template, so since #484 they skip a diff that touches only `docs/**`, `**/*.md`,
`.github/ISSUE_TEMPLATE/**` or `LICENSE`: `load-tests.yml`, `codeql.yml`, `inquisitor.yml`,
`copilot-review.yml` and `dependency-review.yml`. `e2e-tests.yml` keeps that filter on `push`
only: it reports the required `E2E Tests` context, so a docs-only pull request runs it (#910).
`findings-regressions.yml` is filtered the other way: a pull request runs it only when it touches
`async-findings/regressions/**`, `async-findings/usefulness-support/**`, `versions/pom.xml`,
`.github/scripts/findings_legs.py` or the workflow itself, and then only the builds it can change
(#2129): that script picks a build whose directory changed or whose pom reads a changed version, one
build per JDK for a change that reaches them all, and one build for a change that reaches none. Each leg resolves a
third-party project's whole dependency tree, and all of them on every push drew 429s from Maven Central
that failed required workflows. It is not required; every build also runs nightly and on demand, which
is where a library change that stops catching a pinned defect shows.

`tests.yml`, `gradle-tests.yml` and `guardrails.yml` are deliberately **not** filtered. With
`e2e-tests.yml` and `corpus.yml` they report the eleven contexts `main` requires, and GitHub does
not read "never ran" as "passed": a
pull request whose required check never reported sits at BLOCKED with every visible check green
and no way forward but an admin merge. That is worse than the fan-out. `corpus.yml` is not
filtered either, because `CorpusClaimsInDocsTest` reads `README.md` and
`docs/analysis/corpus-eval.md` - a prose change there is exactly what it checks.

`RequiredCheckIsNeverPathFilteredTest` holds that line: it fails if a workflow declaring a
required job name also declares a `paths` or `paths-ignore` filter on a pull-request trigger.
Its list of required job names is a copy of branch protection and must change with it; until
#910 it lacked `E2E Tests` and `Corpus Eval`, which is how `e2e-tests.yml` kept a filter while
required.

## How long a test job may run

On Ubuntu each suite runs as a `Test Shard` job in `tests.yml`, which stops after 75 minutes, and
its "Run the suite" step after 60; the Windows legs run the whole suite unsplit, and
their `Test Suite` job stops after 90 minutes and its "Run library tests and install artifact" step
after 75 (#1516). A shard is at most about a third of the whole suite, so it keeps the whole suite's
margin. Without a bound, a test that hangs holds the runner for GitHub's
default of 360 minutes, and its log cannot be read until then or until someone cancels the run.
The step normally takes 11 to 21 minutes on Ubuntu and up to 30 on Windows and macOS (twelve green
runs, 2026-11-28); a starved Ubuntu runner on PR #1515 took 59 minutes and passed, which the step
bound still lets through. `TestSuiteTimeoutTest` fails if any of these bounds is removed, drops below
60 minutes, or reaches 360.

A shard that prints nothing for five minutes has the threads of every JVM dumped once, by
`.github/scripts/run-watched.sh`: into the log, and into `threads-JDK-SUITE.txt` in the shard's
artifact. On 2026-12-31 the JDK 27 core shard stopped between two test classes and was killed 57
minutes later with nothing in its log to say what it waited for (#2363). A green shard was silent for
at most 40 s (13 jobs of one run that day). `HungShardLeavesAThreadDumpTest` runs the script and fails
if the shards stop using it. Read the Maven JVM's stacks as well as the two test JVMs'.
