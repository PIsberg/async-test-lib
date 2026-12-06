# Calcite 1.42.0 (Avatica 1.28.0): statements created on one shared connection collide, two causes, both confirmed by patch

Build: `org.apache.calcite:calcite-core` 1.42.0 (latest on Maven Central, lastUpdated 2026-05-31) with `avatica-core` 1.28.0 (what it resolves), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/calcite](../probes/calcite). Agent: `includes=com.example;org.apache.calcite`, alone and with `fields=true;collections=true`.

Picked for severity: the embedded SQL engine behind many query layers; a duplicated statement id means one statement's close or result can land on another statement's handle.

## Result

One defect with two causes, both read in source and both removed by a patch. The embedded driver (`jdbc:calcite:`, `lex=JAVA`, `ReflectiveSchema` over a 1,000-row array) is correct everywhere else I ran it.

| Probe | Setup | Result |
|---|---|---|
| `Cal per` | 8 threads x 100 prepared queries, one connection per thread, shared `Hr` object | 800 of 800 right |
| `Cal shared` | 8 threads x 100 `createStatement` + query on ONE shared connection | 788 right, 12 threw |
| `Cal shared` | 16 threads x 300, same | 4,753 right, 47 threw; later runs 4,765 right, 35 threw |
| `Cal shared` + patch 1 (`statementMap` to `ConcurrentHashMap`) | 16 x 300 | 59 threw, now `AssertionError` in `addStatement` (a duplicate id) |
| `Cal shared` + patch 2 (`synchronized (connection)` around the id increment) | 16 x 300 | 8 threw |
| `Cal shared` + both patches | 16 x 300, three runs | 4,800 of 4,800, 0 threw, each run |
| `Cal cancel` | 30 rounds: `Statement.cancel()` from another thread on a 3-way self join | 30 of 30 cancelled, 0 hung, connection reusable every time |
| `Cal close` | 30 rounds: `Connection.close()` from another thread mid-query | 29 finished, 1 `SQLException`, 0 hung |
| `Cal schema` | writer adds and removes a sub-schema on the root schema while 8 readers query (statements created under a lock) | 71 right, 1,529 of 1,600 threw `ConcurrentModificationException` from `CachingCalciteSchema.snapshot` (TreeMap iterator) |

Causes, in the order a caller meets them:

1. `avatica/MetaImpl.createStatement` (1.28.0, line 200): `new StatementHandle(ch.id, connection.statementCount++, null)`. `statementCount` is a plain `int` on `AvaticaConnection`, so two threads get the same id.
2. `CalciteConnectionImpl.CalciteServerImpl.statementMap` (calcite-core 1.42.0, line 372) is a plain `HashMap`, mutated by `addStatement` and `removeStatement` from whichever thread creates or closes a statement.

What the caller sees: `AssertionError` from `addStatement` (`previous != null`, two statements with one id) and `AssertionError: no statement` caused by `NoSuchStatementException` from `getCancelFlag` (the other statement's close removed the entry first). The results that did come back were never wrong (0 wrong in every run); the failures are exceptions.

A JDBC `Connection` shared by threads is a use some drivers forbid. I found no thread-safety statement in the javadoc of `CalciteConnection`, `CalciteSchema` or `CachingCalciteSchema`; I did not read the Calcite or Avatica web documentation, and I did not check what the JDBC specification requires. The `Cal schema` row is the same kind of use (a schema mutated while queries run) and I did not write a patch for it, so I do not claim it as a defect.

Read, not run: `Interpreter.start` (calcite-core line 139) is the only `catch (InterruptedException)` in calcite-core and does `e.printStackTrace()` without restoring the flag. Every `Node.run()` implementation I grepped only declares the exception; none blocks, so I could not provoke it.

## Upstream search

Not reported for the embedded driver. JIRA CALCITE-906 and CALCITE-4489 (both Closed) are the same defect class, "Avatica JdbcMeta statement IDs" not unique and a concurrency problem, fixed in the remote server's `JdbcMeta`; I did not read their fixes. JIRA queries for `NoSuchStatementException`, `CalciteServerImpl`, `concurrent createStatement` and `thread-safe Connection` and `gh search issues` in apache/calcite and apache/calcite-avatica for `statementCount` found nothing for `MetaImpl.statementCount` or `CalciteServerImpl.statementMap`.

## async-test-lib

`SharedConnectionTest`: 8 workers, 300 rounds, `createStatement` + query + close on one shared connection; `detectAll = true`.

| Agent | Queries right | Test time | Reported |
|---|---|---|---|
| off | 2,361 of 2,400 (39 threw) | 29.1 s | nothing (the count is my own) |
| default | 2,349 of 2,400 (51 threw) | 52.2 s | `AtomicityValidator` PROMPT, 27 lines, mostly per-call objects (`SqlSelect.selectList`, `RelOptCluster.hintStrategies`, ...); the one that touches the cause is `CalciteServerStatementImpl.signature`, not `statementCount` or `statementMap` |
| `fields=true;collections=true` | not printed: the run hit its 250 s timeout at 101 of 300 rounds | 269 s | `AtomicityValidator` PROMPT names `AvaticaConnection.statementCount` twice (mixed compound access, check/use window, 8 threads); `SharedCollectionDetector` PROMPT lists `HashMap` write operations from 8 threads (1,591 writes) among other maps; `NonAtomicConcurrentMapUpdateDetector` VERDICT, 148 lines of get-then-remove on a `ConcurrentHashMap` keyed by statement id (the connection's `statementMap`, a consequence of the duplicate ids); `LivelockDetector` PROMPT |

The library named `statementCount` only with `fields=true`, at PROMPT trust among about 30 other fields. Existing #1974 asks for a plain-field lost update at default settings: comment drafted. The `fields=true` slowdown (about 9x here, 29 s to at least 269 s) matches #1973: comment drafted. The agent also printed `Failed to instrument org.apache.calcite.runtime.SqlFunctions: ArrayIndexOutOfBoundsException: Index 65536 out of bounds for length 334` under `fields=true;collections=true`: new issue drafted (like #1992, a different exception).

## Running it

```bash
cd async-findings/probes/calcite
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dthreads=16 -Dper=300 -cp "$CP" com.example.Cal shared      # also: per, cancel, close, schema
mvn -B test -Dtest=SharedConnectionTest        # add -Dprobe.agent= to run without the agent
```

The patched control: compile the two edits in `patches/` (`CalciteConnectionImpl.java` from the calcite-core 1.42.0 sources jar, `MetaImpl.java` from avatica-core 1.28.0) with `javac -proc:none -cp "$(cat target/cp.txt)"` into a directory and put it first on the class path.

## Not verified

- The JDBC specification and the Calcite and Avatica web documentation on connection thread safety; the Avatica 1.29.0 release (the sources I read are 1.28.0, what calcite-core 1.42.0 resolves; `MetaImpl.java` in 1.29.0 has the same line).
- `PreparedStatement` objects shared by threads, the plan and metadata caches under many connections, Janino-compiled code caches, the remote `JdbcMeta` server, `Hook` listeners, the interpreter path, a CSV adapter, other JDKs, async-test-lib main.
