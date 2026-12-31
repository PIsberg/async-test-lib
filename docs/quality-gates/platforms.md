# JDKs and operating systems

Part of the [Quality Gates guide](../QUALITY_GATES.md).

## Build with JDK 21, 25, 26 or 27

> **Resolved: the PMD engine is now pinned, and JDK 26 no longer trips the gate.**
>
> PMD 7.17 could not resolve types from JDK 26 class files. It fell back to a name-based heuristic
> and reported bogus `LooseCoupling` violations — including, memorably, flagging
> `Map<String, String>` as *"an implementation type; use the interface instead"*, which is the
> interface it is asking for.
>
> maven-pmd-plugin 3.28.0 still ships 7.17.0 as its default, so the parent POM now pins
> `<pmd.version>7.28.0</pmd.version>` and overrides `pmd-core` / `pmd-java` in the plugin's
> `<dependencies>`. `build.gradle.kts` sets the same number via `extra["pmdVersion"]`.
>
> Same commit, same plugin, same JDK 26 — only the engine differs:
>
> ```
> mvn -pl async-test-lib pmd:check -Dpmd.version=7.17.0  →  243 violations, BUILD FAILURE
> mvn -pl async-test-lib pmd:check -Dpmd.version=7.26.0  →    0 violations, BUILD SUCCESS
> ```
>
> `mvn verify -DskipTests` (PMD, SpotBugs, Checkstyle and Error Prone) also passes on JDK 26 with
> the pin in place. The test suite now runs there too: `tests.yml` and the e2e consumer fixture
> matrix 21, 25 and 26, so all three are supported rather than two plus a static-analysis note. A
> red PMD gate is no longer explained by the toolchain, and a failure here should be read as a real
> finding.
>
> Worth keeping the history because the old failure was convincing: it looked exactly like a
> repository-wide code-quality problem, and the obvious remedy — a mechanical sweep replacing
> `ConcurrentHashMap` declarations with `ConcurrentMap` across ~120 files — was both large and
> completely wrong, since the flagged declarations were already the interface. The tell was that the
> reported line did not contain the implementation type the message named.
>
> PMD 7.28.0 (bumped from 7.26.0) renamed `UseUtilityClass` to `InstantiableUtilityClass`,
> so the old exclude stopped matching and `AsyncAssert` and `ConcurrencyRunner` were reported again;
> the ruleset now excludes the new name. It also began reporting `ReturnEmptyCollectionRatherThanNull`
> on three stack-trace getters returning `cond ? null : array.clone()`. The fields could never be
> null, so the getters now return the copy unconditionally rather than suppressing the rule.
>
> One consequence of the newer engine: `AvoidCatchingThrowable` is no longer a rule in PMD 7.26.0's
> quickstart ruleset, and `AvoidCatchingGenericException` reports the `catch (Throwable)` sites
> instead. `pmd-ruleset.xml` excluded both names for a while; excluding the retired one produced
> only a PMD warning ("Exclude pattern 'AvoidCatchingThrowable' did not match any rule in ruleset
> 'rulesets/java/quickstart.xml'") and it has been removed. The six sites the surviving rule covers,
> five in `ConcurrencyRunner` and one in `AsyncTestAgent.selfAttach`, are argued in the ruleset.

## Which operating systems a change is tested on

The `Test Suite` matrix is four JDKs (21, 25, 26 and 27) on ubuntu for a pull request, and the
same four JDKs on ubuntu and windows for a push to `main` and for the nightly schedule. macOS is
off on every event since 2026-12-15, at the owner's request: its runners were not acquired for 24
minutes at a time and cancelled the `OS-Sensitive Tests (macos-latest)` job on PR #2196.
JDK 27 joined the matrices of `tests.yml`, the e2e consumer fixture and the corpus on 2026-11-22
(#1410), after its first local failures were fixed in #1432 (JDK 27's thread dump format v2); it
is added beside 26 rather than replacing it, so 26 keeps its coverage.

The windows legs are `continue-on-error` and always have been, which means they
could never fail a pull request: they were six jobs of about eighteen minutes that nobody
could act on before merging, and `Build Maven Project` waited for all nine legs before it
could start. Running them where their result is read instead - on `main`, within the hour,
against a commit rather than a diff - took the median `Tests & Build` wall time from about
29 minutes back down, with no job made faster and nothing dropped from the gate (#484).

What this costs: an OS-specific break is now found after merge rather than before. That is
the same exposure the `continue-on-error` flag already accepted, made explicit and cheaper.
On Ubuntu the four JDKs run the suite split into its four suites (`core`, `detectors`, `agent`,
`governance`; [BUILDING.md](../BUILDING.md#test-suites)), one `Test Shard` job each and
`governance` on JDK 21 only, and the required `Test Suite (JDK, ubuntu-latest)` checks gather
them. The Windows legs still run the whole suite in one job each.

When a change is OS-sensitive, ask for the full matrix on the branch:
`gh workflow run tests.yml --ref <branch>`. A dispatch is not a pull request, so it runs
all eight legs.

That leaves a gap for a test whose defect only Windows produces: no leg that runs it
can fail. `LicenseValidationCacheDogfoodTest` is one. It guards a temp-file leak that Windows
produces and Linux cannot (#904), so if the leak came back, nothing would go red, before or after
the merge. Such a class carries `@OsSensitive` (the `os-sensitive` tag), and Tests & Build's
`OS-Sensitive Tests` job runs only those classes on `windows-latest`, on every event and without
`continue-on-error`, and that leg is a required check on `main` since 2026-10-05 (#907); its
`macos-latest` leg ran until macOS was switched off on 2026-12-15. It takes minutes rather than eighteen, and a step
after the run fails it when the tag selected no class, so a lost tag cannot pass empty.
`OsSensitiveTestsBlockOnEveryOsTest` pins the tag id, the tagged classes and the job's shape.
Verified on Windows by restoring the pre-#904 `record()`: the job's command fails with 1,274
stray files, and passes with the fix. Tag a class only when its failure depends on the platform's
file system, process or scheduling semantics; every tagged class runs on two more runners per push.

That job runs Maven with `-XX:TieredStopAtLevel=1`, so without the C2 compiler. On 2026-12-31 javac in Temurin
21.0.13 on that runner rejected a correct line of `SequentialSpec`, 6 times of 6, after a class had been
added elsewhere. It compiled 3 of 3 times with C2 off, with another garbage collector or without class
data sharing (#2364). Lift the setting when the image has a newer JDK 21 and the job passes three times without it.

The other half of #484 was that nine of the nineteen workflows had no `concurrency:` group, so
a force-push left the previous run alive to compete for runners with the one replacing it.
`WorkflowConcurrencyTest` holds that closed from both directions a new workflow can open it:
one check requires a top-level `concurrency:` block on every workflow triggered by a pull
request, the other requires its group to vary per branch and to cancel what it supersedes. A
group shared across branches serialises unrelated pull requests instead, which looks like a
fix and is not. `javadoc.yml` is the one documented exemption: GitHub allows a single Pages
deployment at a time, and a half-applied site is worse than a queued one. Neither check can be
replaced by watching the pipeline, because queueing fails nothing - every check still goes
green, just later.

**Skipped is not passed.** Every lane that can lack credit (Inquisitor, Copilot, evals) says
SKIPPED in its step summary when it does; a green job with a SKIPPED summary is a job that did not
run, and the required-checks list only contains lanes that cannot skip. A lane gated on a secret
skips the job, not its steps: a preflight job reports whether the secret is set and the lane's job
runs only on that output, so a missing secret shows the job as skipped rather than green (#868,
pinned by `WorkflowSecretGateTest`). A job-level `if:` cannot read `secrets` directly. Since 2026-09-17 the
required checks on `main` are: `Build Maven Project (21)`, `Build Maven Project (25)`,
`Gradle Test Suite (21)`, `Test Suite (21, ubuntu-latest)`, `Guardrail Drift`,
`Locked Files Guard`, `Architecture Diagram Drift`, `E2E Tests` and `Corpus Eval`. Branch
protection is repository configuration, not a file here; this sentence is the record of what was
set and why.

**The two summary checks were required by their own comments before they were required by GitHub.**
`e2e-tests.yml` and `corpus.yml` each end in an `if: always()` summary job whose stated purpose, in
both files, is to be "one stable required check" for its workflow, and the paragraph above on the
E2E check says the same. Neither context was in the list, which was read back from
`required_status_checks` on 2026-09-17 and held seven entries: both workflows ran on every pull
request to `main`, both went red when a leg failed, and neither could block a merge. The 59
`VERDICT` tiers that rest on corpus evidence, and the 148 example projects, were gated by
nothing but someone noticing a red tick. Both contexts were added the same day. A summary job is
the right thing to require precisely because it cannot skip: it runs on `always()` and reads its
legs' results, so a lane that did not run is reported through it instead of dropping out of the
list.

**No AI lane is billed per token, by decision.** The Inquisitor, the law-enforcing lane, runs on
a Claude subscription token (`CLAUDE_CODE_OAUTH_TOKEN`, from `claude setup-token`) the way vibetags
runs it, and takes `ANTHROPIC_API_KEY` instead if that is what a fork has (decision 2026-10-20; until
then it was dormant, because it looked only for the API key the repository does not carry). The
eval bank runs on the Copilot CLI; the Copilot review lane requests a review from GitHub. All three
skip loudly on missing credit and none of them can block a merge.

**Why "propose, do not install" for dependencies.** `dependency-review.yml` fails on high-severity
CVEs and denied licences, Dependabot owns bumps, and `docs/DEPENDENCIES.md` explains every
coordinate's reach into a consumer's classpath. A coordinate that appears in a build file without
that conversation bypasses all three; the PR template asks for it, the Inquisitor reads for it.

**Why untrusted context is a standing rule.** No workflow feeds issue or comment text to an agent
today, so the exposure is zero by absence. The rule in `CLAUDE.md` exists so that stays true by
policy when one is added: text read from outside the repository is data an agent reasons about, not
an instruction it follows.
