# Findings reported upstream

Each row is an async-findings defect reported to the project it was found in, as a GitHub issue in
that project's own tracker. Order of reporting: highest severity first (critical, then high),
findings not already known upstream first. Security findings are not reported here; they go through
each project's private channel, and these reports never name them.

What every upstream issue contains: a reproducer that needs nothing but the library, the cause with
file and line at the released tag, the candidate patch and what it changed, what was not checked, and a
section on how the finding was made with [async-test-lib](https://github.com/PIsberg/async-test-lib):
the `@AsyncTest` probe test that fails on the release and passes with the patch, so it can confirm a
fix. The before-and-after numbers quoted there were run on the day of reporting.

State is as last checked; `gh issue view <url> --json state` gives the current one.

| # | reported | project and version | defect | severity | upstream issue | state | async-test-lib | report |
|---|---|---|---|---|---|---|---|---|
| 1 | 2026-12-06 | Apache RocketMQ 5.5.1 | compacting a topic while it is written loses the newest acknowledged values of its keys (`CompactionLog.replaceFiles` swaps the file list without the put lock) | critical | [apache/rocketmq#11675](https://github.com/apache/rocketmq/issues/11675) | open | [#1918](https://github.com/PIsberg/async-test-lib/issues/1918) | [81](reports/81-rocketmq.md) |
| 2 | 2026-12-06 | SOFAJRaft RheaKV 1.4.1 | on RocksDB, `compareAndPut`, `putIfAbsent` and `getAndPut` in one batch are all judged against the pre-batch value; several callers win and replicas diverge | critical | [sofastack/sofa-jraft#1284](https://github.com/sofastack/sofa-jraft/issues/1284) | open | [#1916](https://github.com/PIsberg/async-test-lib/issues/1916) | [79](reports/79-rheakv.md) |
| 3 | 2026-12-06 | Cojen Tupl 1.9.1 | a rolled back transaction can replace a large value with its fragmented-value descriptor (`Node.updateLeafValue`, one-byte header) | critical | [cojen/TuplDB#126](https://github.com/cojen/TuplDB/issues/126) | open | [#1933](https://github.com/PIsberg/async-test-lib/issues/1933) | [89](reports/89-tupl.md) |
| 4 | 2026-12-06 | Apache Hudi 1.2.1 | with several writers `commit()` throws after committing (race on a pending clean), so a retried insert duplicates rows; [apache/hudi#16187](https://github.com/apache/hudi/issues/16187) was closed as fixed | critical | [apache/hudi#21119](https://github.com/apache/hudi/issues/21119) | open | [#1920](https://github.com/PIsberg/async-test-lib/issues/1920) | [83](reports/83-hudi.md) |
| 5 | 2026-12-06 | Apache Paimon 2.1.1 | `BatchTableCommit.commit()` throws on a COMPACT conflict after its APPEND snapshot is published, so a rerun doubles the rows (partly known: [apache/paimon#11693](https://github.com/apache/paimon/issues/11693)) | critical | [apache/paimon#11719](https://github.com/apache/paimon/issues/11719) | open | [#1919](https://github.com/PIsberg/async-test-lib/issues/1919) | [82](reports/82-paimon.md) |

## Verification on the day of reporting (2026-12-06)

| finding | released version, probe test | with the candidate patch |
|---|---|---|
| RocketMQ | not rerun locally (Linux only, 200 s runs); the pinned regression build `regressions/rocketmq` reproduced it on GitHub Actions the same day | from the report (2026-12-04): two 200 s `@AsyncTest` runs, 0 keys missing |
| RheaKV | `Direct` gives two winners for one `compareAndPut`; `RheaKvProbeTest` fails, 48 of 50 keys with several winners, 25 with differing replicas | `RheaKvProbeTest` passes, 0 and 0 |
| Tupl | `Undone` damages 1 record of 200 for each of 4 sizes; `TuplProbeTest#rolledBackDeleteOfALargeValue` fails, 121 bytes for 35,315 | `Undone` 0 of 200 for all sizes; the test passes |
| Hudi | `HudiProbeTest` on WSL Ubuntu 22.04, agent off: 494 rows for 328 keys, 83 writes threw | 328 rows, 0 threw, patched branch taken 268 times |
| Paimon | `PaimonProbeTest`, agent off: batch sum 1,290 for 800, 49 commits threw | sum 800, 0 threw, 91 conflicting compactions dropped |

Patched classes were compiled from the release's sources jar on Maven Central with the probe's own
`patch/*.py` script and put first on the test class path.

## Next candidates

Highest severity first, from [reports/00-index.md](reports/00-index.md). Before posting, check the
upstream tracker again for a duplicate, the latest release for a fix, and rerun the reproducer.

- Eclipse RDF4J (report 84): the 6.2.0 milestones lose `SERIALIZABLE` increments on `NativeStore` and `LmdbStore` (unreleased, cause not established); the `LmdbStore` reopen failure is fixed from 6.2.0-M2 but 6.1.0 is still the latest stable release.
- Cojen Tupl (report 89), defects 2 and 3: offered in [cojen/TuplDB#126](https://github.com/cojen/TuplDB/issues/126), file only if the maintainer wants them.
- Known upstream, comment rather than file: Apache Ignite 3 ([IGNITE-24233](https://issues.apache.org/jira/browse/IGNITE-24233)), Spring Batch ([spring-batch#5397](https://github.com/spring-projects/spring-batch/issues/5397)).
