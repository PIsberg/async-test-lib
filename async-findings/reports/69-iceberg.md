# Apache Iceberg 1.12.0: a JDBC catalog held under concurrent commits

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1, Windows. iceberg-core and iceberg-api 1.12.0, H2 2.5.252 and embedded PostgreSQL 19, read from Maven Central metadata 2026-12-03/04. Probe `iceberg/`, agent `fields=true;collections=true`, `includes=com.example;org.apache.iceberg`, license mock mode. Metadata only: an `InMemoryFileIO` stands in for data and manifest files, so no real file system or object store is exercised.

Picked for severity: Iceberg's optimistic-concurrency commit protocol is what every engine built on it (Spark, Flink, Trino) relies on for exactly-once table changes; a lost or duplicated commit under concurrent writers would be critical.

## Iceberg: held

`Plain.java` and `Maintain.java` (no async-test-lib) run four kinds of races against one JDBC-catalog table, released together on a barrier, each writer using either its own `JdbcCatalog` instance or one shared instance:

| Race | Setup | Rounds | Outcome |
|---|---|---|---|
| N writers append one file each | H2 and PostgreSQL, 1, 4, 12 writers, own and shared catalog instances | 100 to 550 commit attempts across runs | Every acknowledged append present exactly once; 0 lost, 0 phantom. Losers got `AlreadyExistsException` or `ValidationException`, never a silent drop. |
| Two writers each rewrite (compact) the same one file | same stores | within the above rounds | Never replaced by more than one writer; the loser's commit was refused. |
| N writers set different table properties at once | same stores | same rounds | 0 properties lost from a committed update. |
| Two catalogs race to create the same table name | same stores | same rounds | Exactly one creation succeeded every round; `AlreadyExistsException` on the other. |
| A rollback to the previous snapshot races an `expireSnapshots` on the same table | H2 and PostgreSQL | 300 rounds each | 0 rounds where a file or manifest list still referenced by a surviving snapshot was handed to the delete callback. Most pairs threw instead of both succeeding (`IllegalArgumentException` when expiry found its target still referenced by the `main` ref, `NullPointerException` from a rollback racing a since-expired snapshot, `ValidationException` on an unknown snapshot id); about 1 in 6 rounds (H2 and PostgreSQL alike) had both operations apply, consistent with only one of the two mutating the state the other checked. |
| Two two-step transactions (two appends each) race on one table | H2 and PostgreSQL | 300 rounds | 0 transactions partly visible, acknowledged or not; the usual outcome was one transaction committing and the other's first `commit()` call retrying until the other's full transaction had landed. |

`CatalogProbeTest` (`@AsyncTest`, 6 threads, 100 rounds, each caller appending one file to a shared table): every one of the 600 acknowledged appends was present in the table afterward.

The exceptions on the rollback/expire race are in the open where the code decides what to do with them (not profiled or driven to exhaustion): timing decided which of `IllegalArgumentException`, `NullPointerException` or `ValidationException` surfaced, which is a usability rough edge rather than a correctness one, since nothing destructive happened on the exception paths observed here.

## async-test-lib

No new defect. `SharedCollectionDetector` (PROMPT) on the catalog probe, not examined.

## Not verified

- Real file I/O (S3, HDFS, local disk) and real data/manifest file writes; `InMemoryFileIO` only.
- REST and Hive catalogs; only the JDBC catalog was run.
- Manifest merging, snapshot summaries, branches and tags, metadata-table reads under concurrency.
- Whether the rollback/expire exceptions are documented as the expected outcome of racing those two operations; this was not checked against the reference docs.
