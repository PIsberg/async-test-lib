---
name: release
description: Cut a release of async-test-lib — pick the next version, bump every pinned version string, update the changelog, verify, tag, and push so the publish workflow ships it to Maven Central. Use when the user asks to release, cut a version, ship, or publish the library.
---

# Release async-test-lib

Releasing is tag-driven: pushing a `v*` tag triggers `.github/workflows/publish.yml`, which
builds, signs (GPG + keyless cosign), publishes to **Maven Central**, and creates the GitHub
Release. Your job is everything *before* the tag — the tag is the point of no return.

> `docs/RELEASE.md` is the human-readable equivalent of this skill and is kept in sync with
> it. `publish.yml` remains the ultimate source of truth for what the tag triggers.

## 1. Preflight

Refuse to continue unless all of these hold — report which one failed:

```bash
git rev-parse --abbrev-ref HEAD     # must be main
git status --porcelain              # must be empty
git fetch origin && git status -sb  # must not be behind origin/main
```

A `M CLAUDE.md` with an empty content diff is VibeTags CRLF noise — restore it, don't commit it.

## 2. Pick the next version

Read the current version from `pom.xml` (canonical) and show recent tags:

```bash
grep -m1 '<version>' pom.xml
git tag --sort=-v:refname | head -5
```

If the user already named the version, skip the question and use it. Otherwise **ask with
AskUserQuestion** — never assume the bump. Offer the options that make sense for the current
version, with the resulting tag in each description (examples below assume a current version
of `X.Y.0-RCn`):

| Option | Result | When |
| --- | --- | --- |
| Release the SNAPSHOT | `X.Y.0` | current version is `X.Y.0-SNAPSHOT`, the usual case on main (#2130): new detectors and features since the last release |
| Patch the last release | `X.(Y-1).(Z+1)` | current version is `X.Y.0-SNAPSHOT` and only fixes landed since the last release `X.(Y-1).Z` |
| Promote RC to final | `X.Y.0` | current version is an RC and it's ready |
| Next RC | `X.Y.0-RC(n+1)` | more changes needed before final |
| Minor | `X.(Y+1).0` | new detectors / backward-compatible features |
| Major | `(X+1).0.0` | breaking change to public API |

Main sits on the next minor's `-SNAPSHOT` between releases (step 8), so "Minor" and "Major" are
relative to the last release, not to the SNAPSHOT: from `1.17.0-SNAPSHOT`, a minor is `1.17.0`, not
`1.18.0`. Patch (`X.Y.(Z+1)`) of a version that is already final applies as before. Skip options that don't
make sense for the current version rather than offering nonsense.

Sanity-check the answer: the tag `v<version>` must not already exist, and the version must
sort above the latest tag.

## 3. Bump the version strings

```bash
bash .claude/skills/release/bump-version.sh <new-version>
```

The script rewrites the version where it is a pin, in an allowlist: `pom.xml` and the three module
poms, `versions/pom.xml`, the fixtures' and the corpus's own `<version>` and the language modules'
`<parent><version>` move from the current version; `README.md`, `docs/USAGE.md`,
`docs/QUICK_REFERENCE.md`, `docs/DISTRIBUTION.md` and `skills/async-test-lib/SKILL.md` move from the release
README's install snippet names when the current version is a `-SNAPSHOT`, and stay where they are
on a bump to a `-SNAPSHOT` (#2130).

`versions/pom.xml`'s `<async-test.version>` is the one pin every build outside the reactor
resolves: the 151 examples, both consumer fixtures and the corpus inherit it, and their Gradle
builds read it. It must move with the release. Those builds resolve `mavenLocal()` before
`mavenCentral()`, and CI publishes the working tree there before building them, so a pin left on
an older version silently resolves that **old release from Central** and passes while proving
nothing about the current build. `SatelliteVersionsTest` fails if it disagrees with the reactor
version, and if a Gradle build lists `mavenCentral()` before `mavenLocal()`.

Two things the script leaves alone, and you must not work around:

- **`docs/CHANGELOG.md` and `docs/CHANGELOG-ARCHIVE.md` version headings** — they are history.
- **Minimum-version prose** ("requires async-test-lib 1.7.0+") — a floor, not a pin.
- **The japicmp `<oldVersion>` baseline** in `async-test-lib/pom.xml` — see below.

It also reports any other file still mentioning the old version, for you to judge. The
`<oldVersion>` line will be in that report — that is expected, not a missed pin.

Then **check the japicmp baseline** in `async-test-lib/pom.xml`. It must name the *previous*
release, the one users are upgrading off:

```xml
<oldVersion>
    <dependency>
        ...
        <version>1.9.1</version>   <!-- the release before the one being cut -->
```

**Skipping this is silent.** The baseline sat at 1.6.0 while 1.7.0 through 1.9.1 shipped, so for
six releases the gate compared against an artifact predating every API those releases added — it
could not have failed on breaking any of them. A stale baseline does not report anything; it just
stops protecting the API customers pin against. Bumping it *forward* to the version being cut is
the other half of the same trap: the gate then compares the release against itself, and the
coordinate cannot resolve because it is not on Central yet. `bump-version.sh` skips the
`<oldVersion>` block for exactly that reason, so this stays a deliberate step. `docs/RELEASE.md`
section 2 carries the same instruction.

## 4. Update the changelog

In `docs/CHANGELOG.md`, convert the `## [Unreleased]` heading into
`## [<version>] - <YYYY-MM-DD>` (today's date), and add a fresh empty `## [Unreleased]`
above it. Keep the Keep-a-Changelog section names (`Added`, `Changed`, `Fixed`, `Removed`).

If `[Unreleased]` is empty, don't invent entries — derive them from
`git log --oneline v<previous>..HEAD` and show the user the draft before continuing.

## 5. Verify locally

The tag triggers a publish, so a red build after tagging means a yanked release. Run the
same gates CI runs, on the publish's JDK, and **report failures verbatim rather than working around them**:

In Git Bash:

```bash
export JAVA_HOME="<a JDK 21>"   # publish.yml's JDK (Temurin there); not the machine default
mvn -v | grep -q "Java version: 21" || { echo "run the verify on JDK 21, as publish.yml does"; exit 1; }
mvn --batch-mode clean verify "-Dlicense.mock.mode=true"
```

In PowerShell, where `export` and `|| { }` do not work and the Bash lines above fail open:

```powershell
$env:JAVA_HOME = "<a JDK 21>"
if (-not ((mvn -v) -match 'Java version: 21')) { throw "run the verify on JDK 21, as publish.yml does" }
mvn --batch-mode clean verify "-Dlicense.mock.mode=true"
```

**Run it on JDK 21.** `publish.yml` builds, tests and deploys on 21 only, and SpotBugs and Error
Prone do not report the same things on every JDK: on 2026-12-10 SpotBugs reported
`CT_CONSTRUCTOR_THROW` on every CI job that builds the library on 21 while the same static chain
was green locally on 27 (PR #2088). A verify that passed only on the machine's default JDK (27 here)
can pass locally and go red after the push. `tests.yml` also runs 25, 26 and 27 as parallel legs,
and some tests have failed only on 25 and later, so a local verify on 21 does not replace watching
those legs go green. `mvn -v` is the check that counts: it prints the JDK Maven itself will use,
which is `JAVA_HOME`, not the `java` on `PATH`. Both gates were tried on this machine: they stop
with `JAVA_HOME` at JDK 27 and pass at 21.

- Quote every `-D` arg in PowerShell or Maven parses it as a lifecycle phase.
- The full suite (~133 classes, ~5 min) always runs; `-Dtest=` filters are ignored here.
- Local runs need `-Dlicense.mock.mode=true`; CI mocks automatically via the `CI` env var.
- **That one command is the whole gate.** Checkstyle, PMD and SpotBugs are bound to
  `verify` in `pom.xml`, so it runs all three across every module - measured on the 1.11.2
  release: checkstyle 4 executions, PMD 12, SpotBugs 12. Do **not** invoke them as bare
  goals. A bare goal does not build sibling modules, so `async-test-agent` tries to resolve
  `async-test-lib` at the version just bumped to, which exists neither in `~/.m2` nor on
  Central, and the command dies before analysing anything:

  ```
  Could not resolve dependencies for project ...async-test-agent:jar:<version>
  ```

  This skill used to tell you to run them, contradicting `docs/RELEASE.md`, which has said
  not to since the build became a reactor. The doc was right.

## 6. Commit, tag, push

Confirm with the user before this step — pushing the tag publishes to Maven Central, which
cannot be undone (Central does not allow re-releasing a version).

```bash
git add -u && git add <any new files this release introduces>
# NOT `git add -A`: it sweeps in untracked scratch files and any generated
# guardrail output the build left behind. Check `git status` first, and leave
# a dirty file you did not create alone.
git commit -m "chore(release): <version>"
git tag -a "v<version>" -m "Release <version>"
git push origin main
git push origin "v<version>"     # this is what triggers the publish
```

Push the commit **before** the tag, so the workflow builds a commit that exists on `main`.

## 7. Watch the publish (then step 8)

```bash
gh run watch "$(gh run list --workflow=publish.yml --limit 1 --json databaseId -q '.[0].databaseId')"
```

Then confirm the release exists and report the outcome plainly:

```bash
gh release view "v<version>"
```

Maven Central takes ~15–30 min to surface the artifact at
`https://repo1.maven.org/maven2/se/deversity/async-test-lib/async-test-lib/`; the Maven build
plugin goes up in the same bundle as the library (#1099, #1463), and `wait-for-central.sh` waits
for all four artifacts.

The run has a second job, "Publish to the Gradle Plugin Portal", that runs only when the
`GRADLE_PUBLISH_KEY` and `GRADLE_PUBLISH_SECRET` secrets exist. Read the run summary: a warning
from "Gradle plugin not published (no Plugin Portal key)" means the Gradle plugin of this version
is not on the portal, and must be published by hand from the tagged commit (`docs/RELEASE.md`,
"When a release fails"). A warning from the portal check in the publish job itself means the
upload succeeded and the portal has not served the marker yet: for the first version of a new
plugin id that is the portal's manual approval, which the user checks at
`https://plugins.gradle.org/u/PIsberg`.

An `ECONNREFUSED` in the workflow is harden-runner blocking an egress host — add it to
`allowed-endpoints` in `publish.yml`, in the job that failed, not a flake to retry.

## 8. Open the next development version

Once the publish is green and Central serves the release, move main to the next `-SNAPSHOT` on a
branch and open a PR (#2130):

```bash
bash .claude/skills/release/bump-version.sh <X.(Y+1).0>-SNAPSHOT   # 1.17.0-SNAPSHOT after 1.16.0 or 1.16.1
```

Then re-pin the japicmp `<oldVersion>` in `async-test-lib/pom.xml` to the version just
released: it is now the newest release below the version main builds, which
`JapicmpBaselineIsThePreviousReleaseTest` checks. Add a fresh empty `## [Unreleased]` to the
changelog if step 4 did not.

**Why main never stays on a released number.** A `mvn install` from main writes its jar to
`~/.m2` under the coordinate it builds. On a released number that jar shadows the one Central
serves for every consumer on the machine: during the 1.15.2 release a local build installed a
1.15.2 jar whose sha1 differed from Central's, and on 2026-08-08 a downstream sweep drew a wrong
conclusion from local 1.6.0 to 1.7.3 jars. A `-SNAPSHOT` coordinate is never on Central.

A `-SNAPSHOT` target leaves `README.md`, `docs/USAGE.md`, `docs/QUICK_REFERENCE.md`,
`docs/DISTRIBUTION.md` and `skills/async-test-lib/SKILL.md` on the last release, since users copy from them;
the release bump in step 3 moves them from the release README's install snippet names. `publish.yml` refuses a tag
whose version is not the poms' version, and a `-SNAPSHOT` pom, before it signs or deploys anything.

## If the publish fails

Fix forward. The version, the tag, and the commit are all cheap; a half-published Central
version is not.

- **Failed before the Central upload** (build, test, GPG import): fix, then move the tag —
  `git tag -d v<version> && git push origin :refs/tags/v<version>`, commit the fix, re-tag.
- **Failed after the Central upload succeeded**: the version is burned. Do not retry it —
  bump to the next patch/RC and release that instead. Two exceptions, both in `docs/RELEASE.md`:
  the Maven plugin's own deploy, whose coordinates Central never saw, can be deployed again for
  the same version; and the Gradle Plugin Portal job, which touches nothing on Central, is
  re-run alone or done by hand with `publishPlugins`.

Tell the user which case it is before touching any tag.
