# Support, versioning and end-of-life policy

What a team adopting this library can rely on, and for how long. Written to be answerable in a
dependency review rather than to be reassuring.

## Versioning

The project follows [Semantic Versioning 2.0.0](https://semver.org/spec/v2.0.0.html) for the
`async-test-lib` artifact's public API.

| Change | Version bump |
|---|---|
| Removing or narrowing a public signature | major |
| Removing a `DetectorType` constant | major |
| Changing a detector's default from on to off | major |
| Renaming a log event asserted in `ConcurrencyRunnerLogContractTest` | major |
| Adding a detector, a config option, an overload | minor |
| A detector firing on a case it previously missed | minor |
| Fixing a detector that fired on correct code | patch |
| Report wording, log wording at DEBUG, docs | patch |

Binary compatibility against the previous release is enforced by
[japicmp](https://siom79.github.io/japicmp/) in the `async-test-lib` module's build, not by
review. A breaking change that has not had its major bump fails the build.

**The 1.13.0 exception.** 1.13.0 is a minor release that breaks the public API: it removes what
1.12 deprecated (the per-detector `@AsyncTest` attributes, the `*Monitor()` accessors, the
`spi.adapters` bridge), makes three SPI methods default, and changes what a bare `@AsyncTest`
selects. The owner chose on 2026-10-06 to keep the 1.x line rather than call it 2.0.0.
[migration/1.13.0.md](migration/1.13.0.md) describes every change. japicmp waived exactly those breaks by name in
`async-test-lib/pom.xml` while its baseline was 1.12.4; 1.13.2 moved the baseline to 1.13.1 and
deleted the waiver, so every break against 1.13.1 fails the build. 1.13.0 itself never reached Maven Central (#949), so the first 1.13
on Central is 1.13.1, which ships the same breaks.

**The 1.14.1 exception.** 1.14.1 is a patch release carrying what the table above calls minor:
detectors that now fire on cases they missed, and four behaviour changes that can turn a green build
red, listed under Upgrading in [its changelog entry](CHANGELOG.md). The owner chose on 2026-11-04 to
keep the patch number. japicmp sees neither kind of change, because the signatures stay compatible.

**The 1.14.2 exception.** 1.14.2 is a patch release carrying minor content again: a new detector,
`KOTLIN_MUTEX_REENTRANCY`, detectors that now fire on cases they missed, and a discovery check that can
turn a green build red, listed under Upgrading in [its changelog entry](CHANGELOG.md). The owner chose
on 2026-11-08 to keep the patch number.

**The 1.14.3 exception.** 1.14.3 is a patch release carrying minor content a third time: a new
agent option, `arrays=true`, and detectors that now fire on cases they missed, listed under
Upgrading in [its changelog entry](CHANGELOG.md). The owner chose on 2026-11-14 to keep the patch
number.

**The 1.14.4 exception.** 1.14.4 is a patch release carrying minor content a fourth time: two new
public overloads on `ScopeConfigurationMisuseDetector`, an `AssertionError` on a thread the test
body started now failing the test, and detectors that now fire on cases they missed, listed under
Upgrading in [its changelog entry](CHANGELOG.md). The owner asked for 1.14.4 on 2026-11-21.

**The 1.15.1 exception.** 1.15.1 is a patch release carrying minor content again: new public API
on `SequentialSpec` and `OperationHistory.Partition`, detectors that now report pending futures they
missed, and a `NonAtomicConcurrentMapUpdateDetector` finding text that per-finding baseline entries
no longer match, listed under Upgrading in [its changelog entry](CHANGELOG.md). The owner asked for
1.15.1 on 2026-12-07.

**The 1.15.2 exception.** 1.15.2 is a patch release carrying minor content again: two new
`@AsyncTest` attributes, `perturb` and `injectInterrupts`, new public API on `RunOutcomes`,
`SequentialSpec` and `OperationHistory`, and detectors that now fire on cases they missed, listed
under Upgrading in [its changelog entry](CHANGELOG.md). The owner asked for 1.15.2 on 2026-12-12.

**The 1.15.3 exception.** 1.15.3 is a patch release carrying minor content again: new public hook
methods the agent and the runner call, and detectors that now fire on cases they missed, listed
under Upgrading in [its changelog entry](CHANGELOG.md). The owner asked for 1.15.3 on 2026-12-14.

**What is not covered.** Anything in a package containing `internal`,
the exact text of a report or an assertion message, and the `async-test-agent` and
`async-test-analysis` artifacts' internals. The agent's `-javaagent` contract and the analysis
module's `StaticPinningScanner` entry point *are* covered.

**Detector counts are not an API.** The number of detectors goes up. Code that depends on
`DetectorType.values().length` will break, by design.

## Java baseline

| | Supported |
|---|---|
| Compiles and runs on | JDK 21 and later |
| Verified in CI on | JDK 21, JDK 25 |
| Bytecode target | 21 |

Raising the baseline is a major-version change. Detectors for features newer than the baseline
(the FFM API, JDK 25/26 concurrency types) are written against `Object` and reflection so they
compile on 21 and light up on the JDK that has the feature; they report nothing rather than failing
where it is absent.

## JUnit

See the compatibility matrix in [BUILDING.md](BUILDING.md#junit-compatibility). The supported range
is verified in CI against the `consumer-fixture` module rather than asserted here.

## Release cadence and support window

There is no fixed cadence. Releases happen when there is something worth releasing.

| Line | Status |
|---|---|
| Latest minor of the current major | Supported: bug fixes, security fixes |
| Previous minor of the current major | Security fixes for 6 months after the next minor ships |
| Previous major | Security fixes for 12 months after the next major ships |
| Anything older | Unsupported |

"Supported" means a fix ships in a new patch release. It does not mean a fix within a fixed number
of days; this is a small project and that promise would not be credible.

## Security

Report vulnerabilities as described in [SECURITY.md](../SECURITY.md). Do not open a public issue for
a vulnerability.

## Deprecation

A public element is deprecated for at least one minor release before removal, carrying
`@Deprecated` and a javadoc `@deprecated` line naming the replacement. Removal happens in the next
major. The per-detector `detectXxx()` booleans on `@AsyncTest`, deprecated in favour of
`preset()` / `includes()` / `excludes()`, were removed in 1.13.0 under the exception above.

## Files at rest

The library writes three kinds of file into a consumer's tree or home directory: baseline files
(`-Dasync-test.baseline`, `report/Baseline`), report output (JSON, JUnit XML, Markdown, SARIF
2.1.0 with its `$schema`), and the license validation cache under `~/.asynctest`. Any of them
can outlive the release that wrote it, so a format change follows expand-contract:

1. **Expand first.** The reader learns the new shape in release N and keeps reading the old one.
   Every reader ignores what it does not know: `#` lines in a baseline, unknown keys in a report.
2. **Contract later.** The writer emits the new shape no earlier than release N+1, so a file
   written by N+1 was already readable by N.
3. **Mark the version.** A new baseline carries `# format-version: 3`
   (`Baseline.FORMAT_VERSION`); a reader that meets a higher version than it knows treats the
   file as unreadable and says so, rather than misreading it. SARIF carries its schema URL. The
   license cache is a single timestamp and has no version to mark.

Version 2 (1.12.3) added a third field, the fingerprint of one accepted finding, and update mode
writes only that shape. It went out without a release that could read it first, which step 2
asks for. A reader from 1.9.4 on refuses a version-2 file by its marker rather than misreading it;
an older one reads a three-field line as a key that matches nothing, so it suppresses less, never
more. Version-1 files still load and mean what they meant. A detector-wide entry accepted findings
nobody had reviewed, and that was judged worse than a downgrade that has to regenerate its file.

Version 3 follows the rule. It keeps the version-2 line shape and changes only the fingerprint:
a digit that follows a letter, a digit, `_` or `$` is part of a name and is kept, where version 2
turned it into `#`, so an entry for `slot1` accepted `slot2` (#1580). 1.15.0 reads it and writes version 2 (the
expand step); the next release writes it to a new file (the contract step). A file that already
holds version-2 entries stays version 2 and keeps meaning what it meant.

`BaselineTest.writtenFilesCarryTheFormatVersionAndOlderFilesStillLoad` pins the marker and the
old-file path; `aVersionThreeEntryForSlot1DoesNotAcceptSlot2` and `aVersionTwoFileKeepsItsMeaning`
pin the two versions side by side. There is no database and no schema migration; this section is the whole
data-at-rest rule.

## Commercial licensing

The library is published under the PolyForm Noncommercial License 1.0.0. Commercial use requires a
licence key; see [LICENSING.md](LICENSING.md) for how the gate behaves and what to configure. The
licensing model is not covered by the versioning policy above, and changes to it are announced in
the changelog.
