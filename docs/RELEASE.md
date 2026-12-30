# Release Process

Releases are **tag-driven**. Pushing a `v*` tag triggers
[`.github/workflows/publish.yml`](../.github/workflows/publish.yml), which builds, signs, and
publishes to **Maven Central**, then creates the GitHub Release. Everything before the tag is
preparation; the tag itself is the point of no return.

> Working in Claude Code? Run the `/release` skill (`.claude/skills/release/SKILL.md`) — it
> automates every step below, including the version bump and the preflight checks. This
> document is the manual equivalent, and the explanation of *why* each step exists.

## What the tag actually triggers

On a `v*` tag push, `publish.yml`:

1. Builds and tests on JDK 21 (Temurin).
2. Imports the GPG key and runs `mvn --batch-mode clean deploy -P release` on the runner image's
   Maven. The `release` profile activates `maven-gpg-plugin`, which signs the artifacts at the
   `verify` phase. Under Maven 3.10.0, `central-publishing-maven-plugin` 0.11.0 built a bundle with
   `.locks/`, `_remote.repositories` and a `maven-metadata-local.xml` beside each module's version
   directory, which the portal rejected; that is why v1.13.0 published nothing (#949), and the job
   pinned Maven 3.9.16 until plugin 0.12.0 fixed it (#974). Before changing either, build the bundle
   offline and read it: `mvn -s <settings with a dummy central server> clean deploy -P release
   -DskipTests -Dgpg.skip=true -DcentralBaseUrl=http://127.0.0.1:9` writes
   `target/central-publishing/central-bundle.zip` and then fails the upload, and the zip must hold
   none of those entries. `PublishBundlesOnASafeMavenTest` refuses the image's Maven with a plugin
   older than 0.12.0, and a pinned Maven at 3.10 or above.
3. Uploads via `central-publishing-maven-plugin`, configured with `autoPublish=true` and
   `waitUntil=uploaded`: **no manual portal action is required**, and nothing stops the
   release once validation passes. `uploaded`, not `published`, because waiting inside
   `mvn deploy` got the job killed mid-poll in 1.7.0 and 1.9.1.
   The `release` profile adds `async-test-maven-plugin` (#1099), a build of its own outside the
   reactor otherwise, as a module, so it goes up in the same bundle as the library: one Central
   deployment a version, since Central counts deployments against the organization's monthly
   release limit (#1463). Its pom is flattened (`flatten-maven-plugin`, `ossrh` mode: no
   parent, a literal version) in every build, and e2e-tests.yml installs it without the
   `versions/pom.xml` parent so the flattened pom is what the quick-start fixture resolves.
4. Signs each JAR and both SBOMs with keyless cosign (Sigstore, via OIDC), producing
   `.sigstore.json` bundles.
5. Generates SLSA build provenance for every attached artifact with
   `actions/attest-build-provenance` (verify with `gh attestation verify <file> --repo
   PIsberg/async-test-lib`).
6. Waits for Maven Central: `.github/scripts/wait-for-central.sh` polls each module's
   `.jar.sha1` on repo1.maven.org, the Maven plugin's included, and compares it with the jar
   the run built, failing the run on a mismatch or when an hour passes without it (#952).
   Before this step a green run meant only "uploaded", and v1.13.0's went green with nothing on
   Central (#949).
7. Only then creates the GitHub Release with the three modules' and the Maven plugin's JARs,
   their `.asc` and `.sigstore.json` signatures, the SBOMs, and the provenance bundle as
   `async-test-lib-<version>.intoto.jsonl`, the one suffix Scorecard's provenance probe counts
   (#961). The order is deliberate (#966): with the Release first, v1.13.0 had a Release marked
   Latest whose coordinates 404'd. `PublishWaitsForCentralTest` pins it. A red wait therefore
   leaves the tag with no GitHub Release; see "When a release fails".

8. In a second job, once the library is on Central, publishes `async-test-gradle-plugin` to the
   Gradle Plugin Portal with `./gradlew -p async-test-gradle-plugin publishPlugins` (#1099), then
   polls the plugin marker on plugins.gradle.org for 10 minutes. Not seeing it is a warning, not a
   failure: the first version of a new plugin id waits for the portal's manual approval. The job
   runs only when the portal key is configured; without it a third job prints a warning saying
   the Gradle plugin was not published, so the gap shows in the run summary rather than as a
   skipped job. A failure in this job is re-run alone (`gh run rerun <id> --job <job-id>`); the
   Maven side is untouched by it.

Required repository secrets: `MAVEN_CENTRAL_USERNAME`, `MAVEN_CENTRAL_PASSWORD`,
`MAVEN_GPG_PRIVATE_KEY`, `MAVEN_GPG_PASSPHRASE`; for the Gradle plugin, `GRADLE_PUBLISH_KEY` and
`GRADLE_PUBLISH_SECRET`, the API key of the Plugin Portal account that owns the `se.deversity`
namespace (<https://plugins.gradle.org/user/profile>, "API Keys").

There is no `<distributionManagement>` in `pom.xml` — the Central plugin handles publication.
The library is **not** published to GitHub Packages. Both build plugins carry the library's
version: `versions/pom.xml`'s `<async-test.version>` is the Maven plugin's `<version>` and the
Gradle plugin's `version`, so the bump script moves them with everything else.

The same tag push independently triggers
[`.github/workflows/javadoc.yml`](../.github/workflows/javadoc.yml), which rebuilds the API
reference at <https://pisberg.github.io/async-test-lib/> and deploys it to GitHub Pages. It does
not wait for `publish.yml`: the version being released is built from the tagged source, and every
earlier release is restored by unpacking its published `-javadoc.jar` from Central. Nothing
generated is committed, so a failed javadoc deploy leaves the repository untouched and can be
re-run from the Actions tab. The site grows by roughly 20 MB per release; `OLDEST_KEPT` in
`.github/scripts/build-javadoc-site.sh` is the knob for dropping old versions if it ever
approaches the 1 GB Pages limit.

## Versioning

Semantic versioning, with `-RCn` for release candidates:

- **MAJOR** (`2.0.0`) — breaking change to public API. That surface is broad: `@AsyncTest`
  attributes, `AsyncTestContext`, the `Detector` / `DetectorFactory` SPI, `Formatter`,
  `Violation`, and `AsyncTestListener` are all consumer-facing (see `CLAUDE.md`).
- **MINOR** (`1.8.0`) — new detectors or backward-compatible features.
- **PATCH** (`1.7.1`) — bug fixes, including detector false-positive fixes.
- **RC** (`1.8.0-RC1`) — pre-release for validation. RCs go to Central like any other version
  and cannot be re-cut once uploaded.

`DetectorType` deserves a specific warning, because it does not look like public API and is.
Removing a constant is **source-breaking for every consumer naming it** in an `excludes`
attribute, and the break lands at compile time in their test sources, not at runtime in ours.
1.7.3 removed `UNCOMMITTED_CHANGES` this way. It was deliberate, documented in the changelog (now [CHANGELOG-ARCHIVE.md](CHANGELOG-ARCHIVE.md)) as
`Removed — … Breaking`, and enumerated in the japicmp excludes — but it shipped as a **PATCH**,
which the rule above says is for bug fixes. The 2026-08-08 downstream sweep found the casualty:
`skill3` failed to compile at eight sites, and only a source change let it move off 1.7.0-RC8.

The rule going forward: a public-API removal is MINOR at the very least, and the changelog entry
must show the compile error a consumer will see, not only the rationale for the removal. The
downstream sweep (`.claude/skills/regression-test/`) is what turns this from a guess into a
measurement — run it before calling a release safe to upgrade to.

## Where the version lives

`pom.xml` is **canonical**. The Gradle build reads the version out of it at configuration
time, so `gradle.properties` is not in this list and does not need bumping. These move together on a release; on a bump to the next `-SNAPSHOT` the five user-facing rows
(`README.md` to `skills/async-test-lib/SKILL.md`) stay on the release, as the paragraph after the table says:

| File | What |
| --- | --- |
| `pom.xml` | `<version>` — canonical |
| `async-test-lib/pom.xml`, `async-test-agent/pom.xml`, `async-test-analysis/pom.xml` | `<parent><version>` — the reactor modules |
| `versions/pom.xml` | `<async-test.version>`, the library version every build outside the reactor resolves |
| `consumer-fixture/pom.xml`, `corpus-eval/pom.xml` | own `<version>` |
| `consumer-fixture-langs/pom.xml` and `consumer-fixture-langs/{kotlin,kotlin-modulepath,groovy,scala,clojure,quickstart,quickstart-plugin}/pom.xml` | own `<version>`, and each module's `<parent><version>` |
| `README.md` | Maven + Gradle install snippets |
| `docs/USAGE.md`, `docs/QUICK_REFERENCE.md`, `docs/DISTRIBUTION.md` | The same install snippets; allowlisted since 1.9.1 after all three drifted to 1.6.0 |
| `skills/async-test-lib/SKILL.md` | Maven + Gradle install snippets |

`bash .claude/skills/release/bump-version.sh <version>` rewrites all of them.

**Between releases main builds the next `-SNAPSHOT`** (#2130), for example `1.17.0-SNAPSHOT` after
1.16.0. A `mvn install` from main used to write its jar under the released coordinate, which then
shadowed the published jar for every consumer on the machine: during the 1.15.2 release a local
build installed a 1.15.2 jar whose sha1 differed from Central's. A `-SNAPSHOT` is never on Central.
So a bump to a `-SNAPSHOT` moves every pin in the table except the five user-facing files
(`README.md`, `docs/USAGE.md`, `docs/QUICK_REFERENCE.md`, `docs/DISTRIBUTION.md`,
`skills/async-test-lib/SKILL.md`), which keep naming the last release users can resolve. The release bump from a
`-SNAPSHOT` then moves those five from the release README's install snippet names, and the rest
from the `-SNAPSHOT`. Main sits on the next minor (`1.17.0-SNAPSHOT` after 1.16.0); a patch of the
last release (`1.16.1`) is cut from it the same way, and step 8 then returns main to
`1.17.0-SNAPSHOT`.
`publish.yml` refuses a tag whose version is not the poms' version, and a `-SNAPSHOT` pom, before
it signs or deploys anything. The builds outside the reactor resolve the `-SNAPSHOT` from
`~/.m2` only, so run `mvn install` before building one locally, as CI does.

**`versions/pom.xml` is load-bearing, not cosmetic.** The examples, both consumer fixtures and
the corpus take `<async-test.version>` from it, resolve `mavenLocal()` before `mavenCentral()`,
and CI publishes the working tree there before building them. Left on anything other than the
current version, every one of them silently resolves that **old release from Maven Central** and
tests code that is not in this repo, passing while proving nothing about the current build.
`SatelliteVersionsTest` fails the build when it disagrees with the reactor version, and when a
Gradle build lists `mavenCentral()` before `mavenLocal()`.

Deliberately **not** rewritten by the bump script:

- `docs/CHANGELOG.md` and `docs/CHANGELOG-ARCHIVE.md` version headings — that is history.
- Prose stating a *minimum* version ("requires async-test-lib 1.7.0+") — semantically a floor,
  not a pin.

## Releasing

### 1. Preflight

On `main`, clean tree, not behind `origin/main`:

```bash
git switch main && git fetch origin && git status -sb
git status --porcelain     # must be empty
```

A modified `CLAUDE.md` with an empty content diff is VibeTags CRLF noise — restore it, don't
commit it.

### 2. Bump the version

```bash
bash .claude/skills/release/bump-version.sh 1.7.0
```

Then re-pin the japicmp baseline in `async-test-lib/pom.xml` to the version you are releasing
*from* — i.e. the previous release, the one users are upgrading off:

```xml
<oldVersion>
    <dependency>
        ...
        <version>1.9.1</version>   <!-- the release before the one being cut -->
```

A version that never reached Central has no artifact to compare against. Mark its changelog
heading `[YANKED]` (Keep a Changelog's marker, as on `## [1.13.0] - 2026-10-08 [YANKED]` in the archive) and both
baseline tests skip it, so 1.13.1 compares against 1.12.4.

**This step is not optional, and skipping it used to be silent.** `JapicmpBaselineFreshnessTest`
now fails the build when `<oldVersion>` is not the newest release in `docs/CHANGELOG.md` below the
version being built, in either direction — left behind, or bumped forward onto the release being
cut. So the step is still yours to do, but forgetting it is now a red test naming the version it
expected rather than a gate that quietly stops protecting anything. The baseline sat at 1.6.0 while 1.7.0
through 1.9.1 shipped, so for six releases the gate compared against an artifact that predated
every API those releases added — it could not have failed on breaking any of them, and the 1.9.1
changelog's claim that japicmp was "green against 1.9.0" described a comparison that never ran.
Bumping it *forward* to the version being cut is the other half of the same trap: the gate then
compares the release against itself, and the coordinate cannot resolve at all because it is not on
Central yet. `bump-version.sh` used to do exactly that — the 1.9.2 bump moved the baseline off the
1.9.1 it had just been re-pinned to — so the script now skips everything between `<oldVersion>` and
`</oldVersion>`, in both its rewrite and its missed-pin check. The `<oldVersion>` line therefore
appears in the script's "prose mentions" report; that is expected, not a missed pin.

A stale baseline does not report anything; it just stops protecting the API your customers pin
against.

Between releases the baseline is the last release: `pom.xml` builds the next `-SNAPSHOT` (#2130),
the newest release below it is the one just shipped, and step 8 re-pins the baseline to it. Before
#2130, `pom.xml` stayed on the version it last released, the newest release below it was the one
before, and the gate could not compare against the version being built (#954). A pull request that removed or changed API added in the latest
release then passed japicmp, and was caught only at the next release: re-pinning the baseline
here, which `JapicmpBaselineFreshnessTest` enforces, puts that API back under comparison before the
tag. Checked on 2026-10-09 with the version bumped to 1.13.2, the baseline re-pinned to the published
1.13.1 and the 1.13.0 waiver deleted: removing `AsyncTestConfig.enabledDetectors()` failed the build
with "Versions of archives indicate a patch change but binary incompatible changes found", and it was
the only incompatibility. Late, not missed. Since #2130 the baseline is the last release from step 8 on, so such a pull
request fails japicmp in its own CI. If such a failure appears at step 4, restore the API or cut a
minor or major instead.

### 3. Update the changelog

In `docs/CHANGELOG.md`, turn `## [Unreleased]` into `## [<version>] - <YYYY-MM-DD>` and add a
fresh empty `## [Unreleased]` above it. Keep the
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/) section names.

### 4. Verify locally

The tag publishes, so a red build after tagging means a burned version. Run what CI runs, on the
JDK the publish runs on:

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

That one command is the whole gate. Checkstyle, PMD and SpotBugs are bound to the `verify`
phase (`<goal>check</goal>` in `pom.xml`), so `verify` runs all three across every module —
there is no separate command to run, and a clean `verify` means the static analysis passed.

**Do not** invoke them as bare goals (`mvn checkstyle:check pmd:check spotbugs:check`). Since
the build became a reactor, that fails before it checks anything:

```
Could not find artifact se.deversity.async-test-lib:async-test-lib:jar:<version> in central
```

A bare goal invocation does not build the sibling modules, so `async-test-agent` tries to
resolve the library from Central — where the version being released does not exist yet. The
failure looks like a broken release and is not one.

Local quirks:

- Quote `-D` args in PowerShell, or Maven parses them as lifecycle phases.
- Local runs need `-Dlicense.mock.mode=true`; CI mocks automatically via the `CI` env var.
- The full suite always runs — Surefire ignores `-Dtest=` filters here.

To exercise the examples against the staged library the way CI does:

```bash
./gradlew publishToMavenLocal -x test
CI=true ./gradlew -p examples test --parallel --continue
```

### 5. Tag and push

```bash
git add -A
git commit -m "chore(release): 1.7.0"
git tag -a v1.7.0 -m "Release 1.7.0"
git push origin main
git push origin v1.7.0      # triggers the publish
```

Push the commit **before** the tag, so the workflow builds a commit that exists on `main`.

### 6. Verify the release

```bash
gh run watch "$(gh run list --workflow=publish.yml --limit 1 --json databaseId -q '.[0].databaseId')"
gh release view v1.7.0
```

Maven Central takes ~15–30 minutes to surface the artifact at
<https://repo1.maven.org/maven2/se/deversity/async-test-lib/async-test-lib/>; the Maven plugin
appears next to it under `async-test-maven-plugin/`. The Gradle plugin shows at
<https://plugins.gradle.org/plugin/se.deversity.async-test> once the portal has processed it,
which for the first version of the id means after its manual approval.

Verify a cosign signature:

```bash
cosign verify-blob --bundle async-test-lib-1.7.0.jar.bundle \
  --certificate-identity-regexp 'https://github.com/PIsberg/async-test-lib' \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com \
  async-test-lib-1.7.0.jar
```

### 7. Sweep the downstream repos

Publishing proves the library builds. It does not prove the release can be *upgraded to*, which
is a different claim and the one that has actually failed. Once Central has the artifact, run
the downstream sweep — the `regression-test` skill in Claude Code, or by hand:

```bash
bash .claude/skills/regression-test/check-published-artifact.sh 1.7.0 --fix   # do this first
bash .claude/skills/regression-test/find-consumers.sh
```

The preflight is not optional. Main moves to the next `-SNAPSHOT` only at step 8, and a tree
checked out at the release tag builds the released number, so an `mvn install` there leaves a jar
in `~/.m2` wearing the release's coordinates,
and every consumer on the machine then resolves uncommitted code while appearing to test the
release. `.claude/skills/regression-test/SKILL.md` has the per-repo commands and the test tiers
that matter.


### 8. Open the next development version

Once Central serves the release, move main to the next `-SNAPSHOT` on a branch and open a PR:

```bash
bash .claude/skills/release/bump-version.sh 1.18.0-SNAPSHOT   # the next minor, after releasing 1.17.0
```

and re-pin the japicmp `<oldVersion>` to the version just released, which is now the newest
release below the version main builds (`JapicmpBaselineIsThePreviousReleaseTest`). With that done
at this step, the release bump in step 2 leaves the baseline where it is: the release being cut is
above it, and it is still the previous release.
## When a release fails

Fix forward. Which recovery applies depends on whether the Central upload succeeded.

**Failed before the Central upload** (compile, test, GPG import, egress block) — the version is
untouched and the tag can be moved:

```bash
git tag -d v1.7.0
git push origin :refs/tags/v1.7.0
# commit the fix, then re-tag and re-push
```

**Failed after the Central upload succeeded** — the version is **burned**. Central does not
permit re-releasing a version, and consumers may already have resolved it. Do not retry the
same number; bump to the next patch or RC and release that.

**The Central wait failed** (step 6 above) — the upload succeeded, so the version is burned, and
the tag has no GitHub Release yet. Do not re-run the job: it would deploy the same version again,
which Central refuses. Read the deployment in the Central portal. If it publishes late, create the
Release by hand from what Central serves (the JARs and their `.asc` files, downloaded from
repo1.maven.org) with `gh release create v<version> <files> --title "Release v<version>"` and the
notes `publish.yml` uses; the cosign bundles and provenance of that run are not recoverable, so
say so in the notes. If it never publishes, as with 1.13.0, mark the changelog heading `[YANKED]`
and release the next patch.

The Maven plugin is in the same bundle as the library since #1463, so it is published or refused
with it; there is no separate plugin deploy to repeat.

**The Gradle Plugin Portal job failed or was skipped**: nothing on Central is affected. Re-run that
job alone (`gh run rerun <run-id> --job <job-id>`), or publish by hand from the tagged commit with
`GRADLE_PUBLISH_KEY=... GRADLE_PUBLISH_SECRET=... ./gradlew -p async-test-gradle-plugin
publishPlugins`. A job that was skipped for want of the key cannot be re-run with it; add the two
secrets, publish by hand for this version, and the next release runs the job.

An `ECONNREFUSED` in the workflow is `harden-runner` blocking an egress host, not a network
flake. Add the host to `allowed-endpoints` in `publish.yml`, in the job that failed: the Gradle
Plugin Portal job has an endpoint list of its own.

## Maintenance

```bash
mvn versions:display-dependency-updates
mvn versions:display-plugin-updates
```

Actions are pinned by commit SHA in the workflows — update those deliberately, not
automatically.
