# CI/CD Integration Guide

async-test ships two ready-made `AsyncTestListener` implementations in the `se.deversity.asynctest.report` package for CI pipeline integration.

## JUnitXmlReportListener

Writes detector findings to a JUnit-compatible XML file that CI dashboards can parse and display as named test failures — not just stderr noise.

### Setup

Register the listener once per test suite (e.g., in a shared base class or JUnit extension):

```java
import se.deversity.asynctest.AsyncTestListenerRegistry;
import se.deversity.asynctest.report.JUnitXmlReportListener;
import org.junit.jupiter.api.BeforeAll;

class MyServiceTest {

    @BeforeAll
    static void setup() {
        AsyncTestListenerRegistry.register(new JUnitXmlReportListener());
    }

    @AsyncTest(threads = 10, invocations = 100)
    void myService_isThreadSafe() {
        // ...
    }
}
```

The report is written automatically when the JVM shuts down. The default output path is:
- Maven: `target/async-test-reports/TEST-AsyncTestConcurrencyReport.xml`
- Gradle: `build/async-test-reports/TEST-AsyncTestConcurrencyReport.xml`

Each finding's report text goes into the `<failure>` element as written to the console, without
the ANSI colour of its severity marker. A character XML 1.0 does not allow, such as a control
character in a thread name, is written as U+FFFD, so the file is well-formed whatever a report
carries ([#1577](https://github.com/PIsberg/async-test-lib/issues/1577)).

Every listener for the same file shares one report, so registering one in the `@BeforeAll` of
several test classes writes one file holding every finding of the JVM, each once
([#1581](https://github.com/PIsberg/async-test-lib/issues/1581)). The file is written once: an explicit
`flush()` writes what every listener for it has been handed so far, and nothing after it is
written. With listeners in several classes, leave the write to the shutdown hook.

To write immediately (e.g., in `@AfterAll` of the only class that registers one):

```java
JUnitXmlReportListener reporter = new JUnitXmlReportListener();
AsyncTestListenerRegistry.register(reporter);

@AfterAll
static void writeReport() {
    reporter.flush(); // idempotent — safe to call multiple times
}
```

### GitHub Actions

```yaml
- name: Run tests
  run: mvn test

- name: Upload async-test detector reports
  uses: actions/upload-artifact@v4
  if: always()
  with:
    name: async-test-concurrency-reports
    path: target/async-test-reports/
    retention-days: 14

# Optional: surface findings as PR annotations (requires a JUnit reporter action)
- name: Publish async-test results
  uses: dorny/test-reporter@v1
  if: always()
  with:
    name: Async-Test Concurrency Findings
    path: target/async-test-reports/TEST-*.xml
    reporter: java-junit
```

### Jenkins

```groovy
stage('Test') {
    steps {
        sh 'mvn test'
    }
    post {
        always {
            junit 'target/async-test-reports/TEST-*.xml'
        }
    }
}
```

### GitLab CI

```yaml
test:
  script:
    - mvn test
  artifacts:
    when: always
    reports:
      junit: target/async-test-reports/TEST-*.xml
    paths:
      - target/async-test-reports/
```

---

## StrictModeListener

Converts any detector report into an immediate test failure. Use this in pipelines where concurrency findings must always break the build.

```java
import se.deversity.asynctest.AsyncTestListenerRegistry;
import se.deversity.asynctest.report.StrictModeListener;

@BeforeAll
static void setup() {
    // Any detector firing fails the test immediately
    AsyncTestListenerRegistry.register(new StrictModeListener());
}
```

You can combine both listeners to get hard failures AND structured reports:

```java
@BeforeAll
static void setup() {
    AsyncTestListenerRegistry.register(new JUnitXmlReportListener());
    AsyncTestListenerRegistry.register(new StrictModeListener());
}
```

The registration order does not matter. The strict failure is thrown once every report has reached
every listener, so the XML report holds every finding, and on a test that already failed or timed
out, that failure stays the one reported, with the strict error attached to it as suppressed
([#1579](https://github.com/PIsberg/async-test-lib/issues/1579)).

---

## Adopting into a codebase that already has findings

Turning `detectAll` on across an existing suite produces findings on day one. Some are real, some
are the access-pattern detectors telling you that an object was touched by two threads and that you
should check the synchronization yourself — see
[the trust tiers](DETECTOR_CATALOG.md#trust-tiers). Either way, a team cannot fix all of them in the
sprint they adopt the library, and a gate that is red from the first commit gets switched off.

The baseline mechanism exists for that. It records the findings you already have so the build gates
only on new ones.

### Recording the baseline

Run once in update mode. Instead of failing, every finding that *would* have failed is written to
the file:

```bash
mvn test -Dasync-test.baseline=async-test-baseline.txt \
         -Dasync-test.baseline.update=true
```

The file is plain text, one `testId | DetectorName | finding` entry per line, sorted and
de-duplicated. The finding is a fingerprint of the report: its summary for a detector that grades
its findings, otherwise each line of the report (a line that starts `accessed at:` is skipped, since
the place can differ from run to run), with counts, thread numbers, timings, the number
in an unnamed object's label (`queue@3`), identity hash codes and colour codes replaced by `#` or
dropped so that the same finding reads the same on every run (lines abridged here; the file holds
each in full):

```
com.example.OrderServiceTest#checksum | SharedMessageDigestDetector | SHARED MESSAGE DIGEST / CRYPTOGRAPHY DETECTED:
com.example.OrderServiceTest#checksum | SharedMessageDigestDetector | - 'order-checksum' accessed from # threads (async-test-worker-#, async-test-worker-#) ...
com.example.OrderServiceTest#checksum | SharedMessageDigestDetector | Why & Fix Guide:
```

**Digits inside names.** A new file is `# format-version: 3`. It keeps a digit that follows a letter,
a digit, `_` or `$`, so an entry for a race on `slot1` does not accept one on `slot2`. It drops
counts, ids, line numbers and numbers the JVM hands out (`Thread-7`, `Foo.java:42`, `(x3)`,
`$Proxy12`). A file from 1.15.0 or earlier is version 2, where every digit becomes `#` and an entry
for `slot1` does accept `slot2`
([#1580](https://github.com/PIsberg/async-test-lib/issues/1580)). It stays version 2, also when update
mode adds to it, so an upgrade does not change what it accepts. To move it to version 3, delete it
and record it again, then review the diff. 1.15.0 reads version 3; an earlier release refuses the
file and says so.

Commit it. Reviewing it in the pull request is the point: each line is a known problem the team has
decided not to fix yet, and a diff that adds lines is visible rather than silent.

### Gating on it

Drop the update flag. Findings listed in the file are suppressed; anything new fails as normal.

```bash
mvn test -Dasync-test.baseline=async-test-baseline.txt -Dasync-test.failOn=HIGH
```

Suppressed findings are announced at `INFO` (`N baselined finding(s) suppressed for <testId>`), so a
baseline that has quietly grown to cover the whole suite is visible in the build log rather than
invisible.

A detector's report is suppressed only when every one of its findings is in the file. When the
same detector reports something new in the same test, the whole report prints and the new findings
are gated; the findings the file already accepts do not fail the run on their own.

Files written before 1.12.3 hold two-field `testId | DetectorName` entries. Those still accept
everything that detector reports in that test, so an upgrade does not change what an existing file
accepts. When such an entry hides a finding the file does not name, the runner says so at `INFO`:

```
baseline.detector-wide.suppressed test=com.example.CacheTest#parallelWarmup detector=SharedCollectionDetector uncovered=3 hint="..."
```

To narrow the entry, delete the line and run once in update mode: the findings of that run are
recorded one by one.

### Shrinking it

The file is the backlog. Delete a line, run the test, fix what it reports. A line that no longer
reproduces can simply be removed — nothing checks that every entry is still needed, so a periodic
`--baseline.update` regeneration into a fresh file and a diff against the committed one is the way
to find entries that have become stale.

### What a baseline does not do

- It suppresses findings, not failures from your own assertions.
- It is keyed on the text of a finding, not on the object or source line behind it. Two findings
  whose reports differ only in counts, thread numbers or hash codes are the same entry, and a
  detector that rewords its report in a new release produces entries the old file does not hold:
  those findings print and fail until the baseline is re-recorded.
- A two-field entry from an older file still accepts every finding of its detector in that test,
  new ones included; the `baseline.detector-wide.suppressed` event is the only sign.
- A missing baseline file is a warning, not an error, and suppresses nothing. A typo in the path
  therefore makes the build stricter rather than looser, which is the safe direction.

### Recommended starting point

| Stage | Configuration |
|---|---|
| First run, see what you have | `failOn = NONE`, read the reports |
| Adopt | `failOn = HIGH, minTrust = TrustTier.VERDICT`, with `presets = {Preset.ESSENTIALS, Preset.CI_GATE}` (1.17.0+) |
| Tighten once that stays green | record a baseline, then lower `minTrust` to `FACT` |
| Tighten again once the baseline stops growing | `minTrust = TrustTier.PROMPT` |

Two independent questions, two settings. `failOn` asks how bad a finding would be if it were real.
`minTrust` asks whether it is real, and it is the one that decides whether a gate is worth having.

A finding's trust tier is a property of the detector that raised it, published in `DetectorTrust`
and measured rather than asserted: `VERDICT` requires a case that fires on the bug and a case that
stays silent on its correctly synchronized twin, and a detector that decides from the JVM's own
state or from synchronization it can see; a gate refuses the tier without both. A detector whose
finding is the test's own record call is at most `FACT`, and one decided by a thread count or a
threshold at most `PROMPT` ([DETECTOR_CATALOG.md](DETECTOR_CATALOG.md#trust-tiers) lists which).
Only `DEADLOCKS` and `COMPLETABLE_FUTURE_COMPLETION_LEAKS` of the `ESSENTIALS` preset carry
`VERDICT`, so on that preset alone the third stage is where most of the gate's coverage comes
from. `CI_GATE` adds every other `VERDICT` detector to the second one. `PROMPT` means the detector saw a pattern it cannot fully model, so a finding is a reason to
look rather than proof of a bug.

Findings below the floor are still printed and still reach every listener, the JSON and the SARIF
output. They just cannot fail the build, which is the difference between a report a team reads and
one it learns to ignore. On a passing run a PROMPT or ADVISORY report prints as one line (detector,
tier, finding count, first finding) unless you pass `-Dasync-test.report.full=true`; listeners and
the report files always get the full text. Report lines that differ only in numbers are shown once
with a count, also on a failing run; the same option shows them all.

Severity is now worth gating on, which it was not before 1.9.7. Until then 86 of the detectors
shipping at the time, 142 in all, set no severity at all and `IssueSeverity.fromReport`
returned `HIGH` for every one of them, so `failOn = HIGH` was close to "fail on anything". Every detector now states a severity
per finding in its structured findings (since #801; before that some stated it in their report
text or in `DetectorDefaultSeverity`, and all but the leaked thread, leaked lock and queue findings, now `HIGH` (#1583), kept that severity), and
`DetectorSeverityMarkerTest` fails the build if one does not. If you are upgrading and your gate
suddenly passes, read the 1.12 entries in [CHANGELOG-ARCHIVE.md](CHANGELOG-ARCHIVE.md): nineteen of them that used to arrive as `HIGH` now declare
`MEDIUM` or `LOW`, and since 1.12.3 the gate reads the severity a detector put in its structured
findings instead of falling back to `HIGH` when its text carried no marker.

---

## SARIF: findings in GitHub code scanning

`SarifFormatter` renders findings as SARIF 2.1.0, which GitHub code scanning, Azure DevOps, GitLab
and SonarQube all ingest. A finding in a build log is read once, by whoever broke the build. A
finding in the code-scanning UI is annotated on the pull request diff, visible to the whole team,
and carries the triage and dismissal workflow they already use for CodeQL.

```java
class SarifCollector implements AsyncTestListener {
    private final List<Violation> found = new CopyOnWriteArrayList<>();

    @Override
    public void onStructuredReport(String detector, IssueSeverity severity, String report) {
        found.add(new Violation(detector, severity, report, List.of(), Map.of(), Instant.now()));
    }

    void writeSarif() throws IOException {
        Files.writeString(Path.of("target/async-test.sarif"), new SarifFormatter().format(found));
    }
}
```

Register it with `AsyncTestListenerRegistry.register(...)` and call `writeSarif()` once the suite
has finished — a JUnit Platform `TestExecutionListener` or a Maven `@AfterSuite`-equivalent hook is
the usual place.

> **Locations via this route.** `onStructuredReport` hands you the detector name, severity and
> rendered report, not the captured sites, so collect `onViolation` instead: each `Violation`
> carries the sites its report printed as frames of the code under test (`Class.method(File.java:42)`),
> distinct, in report order, at most ten, with this library's and the JDK's frames left out
> ([#1582](https://github.com/PIsberg/async-test-lib/issues/1582)). A report that printed no frame
> gives a `Violation` with no site.

```yaml
- name: Upload async-test findings
  if: always()
  uses: github/codeql-action/upload-sarif@v3
  with:
    sarif_file: target/async-test.sarif
    category: async-test
```

`if: always()` matters: the run that produced findings is usually the run that failed, and without
it the upload is skipped exactly when there is something to upload.

### Severity mapping

| `IssueSeverity` | SARIF level | `security-severity` |
|---|---|---|
| CRITICAL | `error` | 9.0 |
| HIGH | `error` | 7.0 |
| MEDIUM | `warning` | 5.0 |
| LOW | `note` | 3.0 |

MEDIUM maps to `warning` rather than `error` deliberately. That is the tier the access-pattern
detectors use for correct-but-shared code, and a tool that blocks a merge over something it cannot
prove gets uninstalled. If your organisation gates on `error` only, this mapping means the
verdict-tier findings gate and the prompt-tier ones inform.

### Locations

A concurrency bug's location is genuinely ambiguous — the interleaving involves at least two
sites. The first captured site becomes the SARIF location and the rest are attached as related
locations. A finding with no captured site is emitted with an empty `locations` array rather than
being pinned to an arbitrary file, which would annotate a line that is not the problem.

GitHub's "SARIF support for code scanning" reference lists `locations` on a result as required.
What code scanning does with a result whose array is empty (refuses the upload, drops the result,
or shows it without a file) has not been verified with a real upload
([#1593](https://github.com/PIsberg/async-test-lib/issues/1593)). Most reports print a site with
its short class name; the SARIF route gets the package back from the site the report rendered, so
the `uri` is the package path and the file (`com/example/orders/PricingCache.java`). A short name
two classes of different packages printed in one JVM stays a bare file name, since no lookup can
tell them apart.

## Choosing a strategy

| Scenario | Recommended |
|----------|-------------|
| New project, enable gradually | `JUnitXmlReportListener` only — visible in CI, does not break builds |
| Mature project, zero-tolerance policy | `StrictModeListener` (optionally combined with `JUnitXmlReportListener`) |
| CI dashboard + hard gate | Both listeners registered together |

---

## SonarQube & Quality Gates Integration

SonarQube and other quality analysis tools can ingest the JUnit XML reports generated by `JUnitXmlReportListener` to count concurrency findings as test execution details or quality issues.

### Configuring SonarQube Scanner

Configure your `sonar-project.properties` or scanner configuration to point to the output directory of the reports:

```properties
# Maven projects
sonar.junit.reportPaths=target/async-test-reports

# Gradle projects
sonar.junit.reportPaths=build/async-test-reports
```

### Enforcing Quality Gates

To prevent merging code with concurrency findings:
1. Register both `StrictModeListener` and `JUnitXmlReportListener` in your test suite setup.
2. If any concurrency finding is detected, the test fails, causing the CI pipeline to exit with a non-zero code.
3. The SonarQube Quality Gate will automatically block the pull request due to the failed tests.
