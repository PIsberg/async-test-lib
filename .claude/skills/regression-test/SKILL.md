---
name: regression-test
description: Run the downstream regression sweep — bump every repo that consumes async-test-lib to a released version, run their suites against the published artifact, fix what breaks, and open a PR per repo. Use when the user asks to regression test a release, test downstream repos, bump consumers, or check what a release broke.
---

# Downstream regression sweep

A release is only as good as what it does to the suites that depend on it. This sweep bumps
every consuming repository to a published version, runs its tests against the artifact from
Maven Central, and opens one PR per repo.

The library's own CI proves the library builds. This proves it can be *upgraded to*, which is
a different claim and the one that has actually failed.

## 0. Preflight — the artifact must be the published one

**Do this first, every time. Nothing downstream means anything until it passes.**

```bash
bash .claude/skills/regression-test/check-published-artifact.sh <version> --fix
```

Main builds the next `-SNAPSHOT` between releases (#2130), but a working tree checked out at a
release tag, or a main from before #2130, still builds the released number, and `mvn install` there
writes a jar into `~/.m2` under the *release's* coordinates. Every consumer on the machine then
resolves the working tree instead of the artifact its users get, and the sweep goes green
against uncommitted code.

It is worth restating how badly this misleads. On 2026-08-08 all three modules at `1.7.3` were
local builds, and so were the cached `1.6.0`, `1.7.1` and `1.7.2` jars. Reading the
`DetectorType` constant set off those cached jars produced a confident, wrong account of which
release removed a constant — the sweep's central finding, derived from the wrong bytes.

Rules that follow from that:

- **Never** reason about a release from `~/.m2` without a sha1 check against Central.
- `mavenLocal()` sitting above `mavenCentral()` (vibetags does this) means Gradle inherits the
  same poisoning. The preflight fixes both, because both read `~/.m2`.
- The script moves impostors aside rather than deleting them. Restore from
  `$TMPDIR/async-test-lib-m2-impostors` if a local build is wanted back.

## 1. Confirm the target version is actually released

```bash
curl -s https://repo1.maven.org/maven2/se/deversity/async-test-lib/async-test-lib/maven-metadata.xml \
  | grep -E "<release>|<latest>"
```

Sweep against a **release**, not an RC and not the working tree. If the user names a version
that is not on Central, stop and say so.

### Before a release: sweep under a throwaway version

When the consumers are already on the latest release, re-sweeping it proves nothing. The useful
run is the one before the tag, while a consumer break can still change what ships. Do it without
touching any release coordinate in `~/.m2`:

1. Add a detached worktree of this repo at `origin/main`. Set `<version>` in the four reactor poms
   (`pom.xml`, `async-test-lib/`, `async-test-agent/`, `async-test-analysis/`) to a version that
   can never be published, such as `<next>-SWEEP`.
2. Install it: `mvn -B -q install -DskipTests -Djacoco.skip=true -Dcheckstyle.skip=true
   -Dpmd.skip=true -Dspotbugs.skip=true -Djapicmp.skip=true -Dcyclonedx.skip=true`.
   Check that the jar carries a class added since the last release (`jar tf`).
3. Pin each consumer worktree (section 4) to that version without committing, and run section 5.
   skill3 needs `mavenLocal()` added.
4. Delete `~/.m2/repository/se/deversity/async-test-lib/*/<next>-SWEEP` afterwards.

After the release publishes, run the normal sweep against Central and open the PRs from that
run. The release's own `mvn clean verify` can leave an `async-test-lib/<next>/*.lastUpdated`
marker in `~/.m2` from a failed lookup; delete it before that run. Used for 1.12.1 on 2026-09-17.

## 2. Discover the consumers

```bash
bash .claude/skills/regression-test/find-consumers.sh
```

One tab-separated line per declaration: `repo`, `file`, `current-version`. It reads whatever
branch each repo happens to have checked out, which is not necessarily `main` — treat the
version it reports as "what that working tree says today", and re-read from `origin/main` once
you are on a clean branch.

Anything it prints that section 3 does not describe is a new consumer. Add it there.

Most of its output is not consumers. It also lists every checkout under `/c/dev/private`,
including this repo's own worktrees (the fixtures, corpus-eval and 151 examples each, repeated
per worktree) and stale worktrees of consumers such as `vibetags-cov`, which still pin old
versions. Filter to the repo names in section 3 before reading versions.

## 3. The known consumers

Everything in this table was measured, and each column exists because getting it wrong produces
a green run that proves nothing.

| Repo | Declares it in | Build command | Async classes |
|---|---|---|---|
| `blindbean` | `blindbean-tests/pom.xml` (bare `<version>`) | `./mvnw -B -pl blindbean-tests -am test` (JDK 26, or 25 with `-Dmaven.compiler.release=25`, as its `docs/BUILD-AND-TEST.md` says) | 7 (25 methods) |
| `vibetags` | `vibetags-parent/pom.xml` (property) **only** | see below (JDK 25, or a Temurin 21; not Oracle 21) | 9 |
| `skill3` | `build.gradle` (literal) | `./gradlew --no-daemon test` (JDK 25, its toolchain and CI JDK, or 21; not 27) | 1 (8 methods) |
| `nanometer` | `pom.xml` (`asynctest.version` property, consumed via `dependencyManagement`) **and** `nanometer-api/build.gradle.kts` **and** `nanometer-example/build.gradle.kts` (literals) | `mvn -B -U -pl nanometer-api -am test` (JDK 21 or later: `release` 21) | 1 (2 methods) |

Whole-suite totals from the 1.15.2 sweep (2026-12-12, all green), for spotting a run that quietly
shrank: blindbean 270 (4 of them skipped), vibetags 5405 + 9 (Maven, 10 skipped) and 5414 (Gradle),
skill3 225 (8 of them in `ConcurrencySafetyTest`), nanometer-api 11. The method counts in the table were taken from
`origin/main` on 2026-12-13.

**Set `JAVA_HOME` per consumer.** This machine's default `JAVA_HOME` is JDK 27, and two consumers
fail on the wrong JDK before a test runs: skill3's Gradle build script dies on 27 with "Unsupported
class file major version 71" from Groovy, so run it on 25 or 21; vibetags' NullAway in JSpecify
mode refuses Oracle JDK 21 (`-XDaddTypeAnnotationsToSymbol` unsupported), so both vibetags tiers fail
to compile on Oracle 21 and run on 25 (a Temurin 21, such as the one under `~/.m2/jdks`, compiles it). Each cost a rerun in the 1.15.2 sweep.

**Count the async classes from the source, not from this table.** The table drifts: blindbean
sat at 11 here for several releases while the source had 7, because the old count included
FHE-named tests that carry no `@AsyncTest`. Match the annotation at the start of a line: a plain
`grep -l "@AsyncTest"` also lists blindbean's `FheContextCloseRaceTest`, whose javadoc only explains
why it uses plain threads. Before treating a lower count as a regression:

```bash
git -C <repo> grep -lE "^\s*@AsyncTest\b" origin/main -- '*src/test*'   # classes
git -C <repo> grep -E "^\s*@AsyncTest\b" origin/main -- '*src/test*' | wc -l   # methods
```

`codekarta` is **not** a consumer — checked 2026-08-08, no dependency and no `@AsyncTest`, only
a passing mention in a `vibetags-usage` skill doc. Do not go looking again unless
`find-consumers.sh` says otherwise.

### blindbean

A fresh worktree has no `build-native/Release`, and every FHE test then errors with "Cannot
load blindbean_fhe native library" (52 errors on 2026-08-17). Point the run at a DLL built from
native source at least as new as the commit under test, with
`-Dblindbean.native.path=<dir>/build-native/Release`. A DLL built before the last native change fails
at class load instead: the main checkout's DLL dated from 2026-10-09, and blindbean #221
(2026-11-15) renamed the decrypt symbols, so in the 1.15.2 sweep it was unusable, and a DLL built
after #221 sat in `C:/dev/tmp/sw1144-blindbean/build-native/Release`. Compare before using one:

```bash
git -C <worktree> log -1 --format=%ci -- blindbean-fhe/src/main/native   # last native change
ls -l --time-style="+%Y-%m-%d %H:%M:%S %z" <dir>/build-native/Release/*.dll   # must be newer
```

A DLL's time says when it was built, not from which checkout: newer than the commit is necessary,
not sufficient, so prefer one you built from the worktree under test. When none is, build it as
blindbean's `docs/BUILD-AND-TEST.md` says (CMake 3.21 or later, vcpkg's SEAL, and on Windows the
static triplet, without which the link fails with `LNK2019: unresolved external symbol
__imp_ilogb`), then point `blindbean.native.path` at it with an absolute path:

```bash
cmake -S blindbean-fhe/src/main/native -B build-native -DCMAKE_TOOLCHAIN_FILE=<vcpkg-root>/scripts/buildsystems/vcpkg.cmake -DVCPKG_TARGET_TRIPLET=x64-windows-static
cmake --build build-native --config Release
```
Run blindbean alone: `FheAsyncConcurrencyTest` has a 60 s per-test budget. On 2026-10-24 the class
took 37 to 55 s for 4 tests on a quiet machine, and 113.6 s, with one test timing out at 61.3 s,
while another session's vibetags `mvn clean install` ran beside it. Other sessions build on this
machine too, so before calling a timeout here a regression, list the running `java` processes and
A/B the class against the previous release (`-Dtest=FheAsyncConcurrencyTest`) back to back.

Use `./mvnw`, not `mvn`. Its enforcer requires Maven `[3.9.0,)`, and the `mvn` on PATH was 3.8.6 for
the sweeps up to 1.14.0 (it is 3.10.1 since, on 2026-12-13; check `mvn -v`), and a plain 3.8.6
`mvn` fails in the parent before it ever compiles a test. The wrapper pins the Maven blindbean tests with.

### vibetags

**One declaration, two build systems.** `vibetags-parent/pom.xml` holds the property and
`vibetags/build.gradle` reads it back with `pomVersion('async-test-lib.version')`, so the pom
is the only place to edit. This used to say "bump both or neither" because the Gradle file
carried a literal; it does not any more, and following the old instruction means hunting for a
version string that is not there. Still run **both** tiers, to confirm the Gradle side picked
the new value up.

`mvn` on PATH was 3.8.6 (3.10.1 on 2026-12-13, which is new enough; check `mvn -v`), and vibetags'
spotbugs plugin requires 3.8.9+, so a plain 3.8.6 `mvn` fails in
`vibetags-annotations` before it compiles anything. `-Dspotbugs.skip=true` does not help: the
check is a plugin prerequisite, not an execution. vibetags has no `mvnw`, so use the Maven the
blindbean wrapper has already downloaded:

```bash
ls ~/.m2/wrapper/dists/            # apache-maven-3.9.11 was there on 2026-09-17
M39=$(echo ~/.m2/wrapper/dists/apache-maven-3.9.11/*/bin/mvn)
```

`/c/tools/apache-maven-3.9.11/bin/mvn` is installed too, and ran the 2026-10-24 sweep.

Expand the glob with `echo` as above. A bare `M39=~/.../*/bin/mvn` assignment keeps the `*`
literally, and `"$M39"` then fails with exit 127 in under a second. Building it from `ls -d` has
the same result when an `ls -F` style alias appends `*` to the executable's name. Either way no
test runs, so read the log for a test count, not just the exit code.

Build order, and the tier that matters:

```bash
cd vibetags-annotations && "$M39" -B -q install -DskipTests   # published to ~/.m2 for both builds
cd ../vibetags          && "$M39" -B test -Pe2e               # 5405 + 9 tests (2026-12-12), JDK 25
cd ../vibetags          && ./gradlew --no-daemon test -Pe2e   # 5414 tests (2026-12-12), JDK 25
```

**Check what the annotations install would overwrite first.** vibetags' `main` builds as its last
release (`<revision>1.4.0</revision>` on 2026-10-24), so the install writes a local build under a
coordinate that is on Central, which is the impostor the preflight exists to prevent, for every
other session on this machine resolving that release. If
`git diff v<vibetags-release> origin/main -- vibetags-annotations/src` is empty, skip the install:
Central's jar is the same source. Either way, isolate the run with a private local repository
holding only the sweep artifacts, so neither tier reads an impostor already in `~/.m2`:

```bash
R=C:/dev/tmp/swv-m2; mkdir -p $R/se/deversity/async-test-lib
for a in async-test-lib async-test-agent async-test-analysis async-test-parent; do
  mkdir -p $R/se/deversity/async-test-lib/$a
  cp -r ~/.m2/repository/se/deversity/async-test-lib/$a/<version> $R/se/deversity/async-test-lib/$a/
done
"$M39" -B test -Pe2e -Dmaven.repo.local=$R                       # Maven tier
./gradlew --no-daemon test -Pe2e -Dmaven.repo.local=$R           # mavenLocal() follows it
```

Confirm the Gradle side with `./gradlew -q dependencies --configuration testRuntimeClasspath
-Dmaven.repo.local=$R | grep async-test`. Delete `$R` afterwards.

The Maven tier runs two surefire executions, so the **last** `Tests run:` summary in the log reads
`9`. That is the second execution, not the total; take both summaries before calling the run
hollow. Gradle prints no count at all: sum `tests="..."` across `build/test-results/test/*.xml`.

**`-Pe2e` is not optional here.** Five of the nine `@AsyncTest` classes carry `@Tag("e2e")`:
EnforcementBaselineAsyncTest, GuardrailFileWriterAsyncTest, LazyFileAppenderAsyncTest,
ModuleSidecarAsyncTest and VibeTagsLoggerAsyncTest (checked against `origin/main` on 2026-10-24),
so a plain `mvn test` skips five of the nine and still goes green. `VibeTagsLoggerConcurrencyTest`
also appears in the results; it has no `@AsyncTest` and does not count toward the nine.

### skill3

Plain `./gradlew --no-daemon test`. No tag split. Its only repository is `mavenCentral()`, so a
pre-release sweep (section 1) must add `mavenLocal()` in the worktree or Gradle cannot resolve the
throwaway version. Pass `--refresh-dependencies` on the run against Central.

### nanometer

Run the Maven build. The two `build.gradle.kts` files carry their own literals: bump them in the
same commit so both builds stay on one version, and say in the PR that only the Maven build ran
locally. Confirm what resolved with
`mvn -B -pl nanometer-api dependency:tree -Dincludes=se.deversity.async-test-lib`.

## 4. Branch gently

Other agents work in these repos. Before touching a checkout:

```bash
git -C <repo> status --porcelain     # dirty? leave it alone and say so
git -C <repo> branch --show-current  # not main? do not switch it
```

If the repo is on anything other than a clean `main`, **use a worktree** so the other agent's
checkout is untouched:

```bash
git -C <repo> fetch -q origin
git -C <repo> worktree add -b chore/async-test-lib-<version> /c/dev/private/.wt-<repo>-atl origin/main
```

Always branch from `origin/main`, never from whatever is checked out, or unrelated commits ride
into the PR. Clean up with `git -C <repo> worktree remove <path>` once the PR is open.

A vibetags worktree fails that removal with `Filename too long`, and leaves the directory behind.
Delete it with a long-path-aware call, then prune:

```powershell
Remove-Item -LiteralPath '\\?\C:\dev\private\<worktree>' -Recurse -Force
git -C vibetags worktree prune
```

Do not assume a checkout stays put: during the 2026-08-08 sweep blindbean was switched to
another branch mid-run by a different agent. The pushed branch and PR were unaffected, which is
the reason to push early.

## 5. Bump, run, and check what actually ran

Bump the pin, then run the command from section 3. When it goes green, **verify the async
classes executed** — a bump that silently stops running them is the failure mode this sweep
exists to catch:

```bash
# Maven
grep -oE "in [a-z.]+\.[A-Za-z]*(Async|Concurrency)[A-Za-z]*Test" <log> | sort -u
# Gradle
ls build/test-results/test/ | grep -iE "async|concurrency"
```

Compare the count against section 3. Fewer classes than expected is a failure even if the build
is green.

## 6. When a bump breaks something

Find out whether the library or the consumer is wrong, and do not guess:

1. Read the error. A `cannot find symbol` on a `DetectorType` constant means the detector set
   changed.
2. Diff the enum across the **sha1-verified** published jars — never `~/.m2` unchecked. The
   preflight script is the pattern; download each version, verify, then
   `javap -cp <jar> se.deversity.asynctest.DetectorType`.
3. Check `docs/CHANGELOG.md` for that version (`docs/CHANGELOG-ARCHIVE.md` for 1.13.2 and older). A removal recorded under **Removed — … Breaking**
   is intentional; fix the consumer. A removal nobody documented is a library defect; fix it
   here and say so.

Worked example, 2026-08-08: skill3 failed to compile at eight sites on
`excludes = DetectorType.UNCOMMITTED_CHANGES`. The verified jars showed the constant present at
1.7.0/1.7.1, still present at 1.7.2, gone at 1.7.3 — matching the CHANGELOG's 1.7.3 "Removed"
entry exactly. Intentional, so the consumer dropped the exclusion; nothing to fix here.

Note the shape of that break for the future: **removing a public `DetectorType` constant is
source-breaking for any consumer naming it in `excludes`**, and 1.7.3 shipped it as a patch
while `docs/RELEASE.md` defines a breaking public-API change as MAJOR. Flag that tension to the
user rather than quietly re-deciding the policy.

## 7. Commit, push, PR — one per repo

Branch `chore/async-test-lib-<version>`. The PR body must carry the evidence, not a claim:

- the exact test counts and the command that produced them
- which async classes ran, listed
- for a break: the compiler error, what changed upstream, why the fix is right
- that the artifact was sha1-verified against Central

Write the body to a file with a quoted heredoc (`<<'EOF'`) and pass `--body-file`. An inline
`--body "..."` lets bash run every backticked span as a command, and the PR opens with a
mangled description.

Open the PRs. **Do not merge them** — that is the user's call, in their repos.

Then follow each PR's checks to the end. `gh pr checks --watch` exits 0 when no check ran at all,
so count what passed rather than trusting the exit code:

```bash
gh pr checks <n> -R PIsberg/<repo> --json bucket --jq '.[].bucket' | sort | uniq -c
```

On 2026-09-17: blindbean 20 pass, vibetags 21 pass and 1 skipping, skill3 5 pass, nanometer 9 pass.

## 8. Report

Per repo: previous version, new version, test counts, async classes run, PR link, and anything
skipped and why. State plainly whether the release is safe to upgrade to. If a consumer needed
a source change, that is a finding about the release, not a footnote.
