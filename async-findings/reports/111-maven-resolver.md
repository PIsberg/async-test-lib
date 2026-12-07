# Apache Maven Resolver 2.0.26: concurrent deploys lose versions from maven-metadata.xml (MEDIUM)

Build: `org.apache.maven.resolver:maven-resolver-supplier-mvn4` 2.0.26 (latest on Maven Central, lastUpdated 2026-11-22), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/maven-resolver](../probes/maven-resolver). Agent: `includes=com.example;org.eclipse.aether;org.apache.maven.resolver`, alone and with `fields=true;collections=true`.

Picked for severity: a repository whose index file is silently incomplete makes released versions unresolvable.

## Result

Resolution held; deployment to one `file://` repository does not.

| Probe | Setup | Result |
|---|---|---|
| `Resolve` | 40 generated artifacts in a `file://` repo; 1, 16 and 48 threads, each its own session on one fresh local repo, 5 rounds | 200, 3,200 and 9,600 resolutions, all bytes equal, no exception |
| `Deploy` | 1 thread, 5 repos | 5 of 5 versions listed |
| `Deploy` | 16 threads, own local repo per thread | 11 of 80 listed; 48 threads x 10 repos: 27 of 480 listed, plus `Could not parse metadata` |
| `Deploy` `-DsharedLocal=true` | 16 threads x 5 repos | 10 of 80 listed |
| `Deploy` `-DsharedLocal=true` | 2 threads x 50 repos | 52 of 100 listed |
| `Deploy` `-DsharedLocal=true` | 16 threads x 10 repos, default locks | 21 of 160 listed; `Failed to delete cached metadata`, `Could not transfer metadata` |
| `Deploy` with `aether.syncContext.named.factory=rwlock-local` and name mapper `static` or `gav` | 16 x 10 | 19 of 160 listed (a JVM-wide lock changes nothing) |
| `Deploy` serialised by `synchronized` | 16 x 10 | 160 of 160 |

## Cause (read, then confirmed by patch)

`DefaultDeployer.deploy` calls `syncContextFactory.newInstance(session, true)`: the lock is shared, so concurrent deploys of one groupId and artifactId run together, each merging its version into the remote `maven-metadata.xml` and writing it back. Patched `DefaultDeployer` (`true` to `false`, compiled against the 2.0.26 jars, overlaid on the classpath): 160 of 160 (16 threads x 10), 480 of 480 (48 threads x 10), 100 of 100 (2 threads x 50). I did not check whether the shared lock is deliberate (for remote repositories whose server serialises writes); on a real HTTP repository the server may mask this, and I did not test one.

## Upstream search

Issue search on apache/maven-resolver for concurrent deploy and metadata loss found only MRESOLVER-114 and MRESOLVER-372 (both closed, other symptoms). Nothing filed from here.

Reported upstream on 2026-12-07 as [apache/maven-resolver#2386](https://github.com/apache/maven-resolver/issues/2386), see [the upstream reports list](../upstream-reports.md).

## async-test-lib

`DeployTest`: 8 workers, 120 rounds, a fresh `file://` repository per round, one version per worker; `detectAll = true`; no assertion. Versions listed at the next round: 221 of 952 (off), 225 of 952 (default), 183 of 952 (fields).

| Agent | Reported |
|---|---|
| off | nothing |
| default | atomicity prompt on `TransferTransportListener.checksumCalculator` (a per-transfer object, see #1871); not the metadata |
| `fields=true;collections=true` | nothing |

The defect is a file-level lost update; no field or collection is shared. Issue [#1975](https://github.com/PIsberg/async-test-lib/issues/1975) [P4]. Main was not run.

## Running it

```bash
cd async-findings/probes/maven-resolver
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -DsharedLocal=true -Dthreads=16 -Drounds=10 -cp "$CP" com.example.Deploy
java -DsharedLocal=true -Dserial=true -Dthreads=16 -Drounds=10 -cp "$CP" com.example.Deploy   # control
mvn -B test -Dtest=DeployTest                   # add -Dprobe.agent= to run without the agent
```

The patch is one line (`DefaultDeployer`, `newInstance(session, true)` to `false`); recompile that one class against the jars and put it first on the classpath.

## Not verified

- An HTTP repository (Nexus, Artifactory), multi-process deploys, `install` into a shared local repository, the Maven 3 supplier, Linux and macOS, async-test-lib main.
- Whether the shared lock is intentional.

