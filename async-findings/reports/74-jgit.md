# JGit 7.8.1: on a reftable repository, two threads sharing one Repository can both win the same compare-and-swap (high)

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1, Windows. org.eclipse.jgit 7.8.1.202611041320-r (latest release in Maven Central metadata, read 2026-12-04). Probe `jgit/`, agent `fields=true;collections=true`, `includes=com.example;org.eclipse.jgit`, license mock mode.

Picked for severity: JGit sits under Git servers and tools, and a ref update reported as successful that then disappears makes commits unreachable.

## Lost ref updates on the reftable backend [high]

`jgit/src/main/java/com/example/CasPairs.java` (no async-test-lib). Each thread reads the branch tip, writes a child commit and calls `RefUpdate.update()` with `setExpectedOldObjectId(tip)`, 200 attempts per thread, bare repository on disk. Three runs:

| Backend | Threads | One shared `Repository`: successes / commits in history | One `Repository` per thread |
|---|---|---|---|
| files | 1, 2, 8 | equal in every run | equal in every run |
| reftable | 1 (control) | 200 / 200 | 200 / 200 |
| reftable | 2 | 399/200, 397/200, 397/200 | nothing lost |
| reftable | 8 | 620/200, 569/200, 553/200 | nothing lost |

With a shared instance, 135 to 199 old values per run were "won" by two or more updates. Every one of those updates returned `FAST_FORWARD`; all but one per old value are not on the branch afterwards, and nothing reports it.

The same holds for the other conditional operations (`More.java`, 200 rounds of 4 threads released together, two runs for reftable):

| Operation on reftable, shared instance | Rounds with more than one winner |
|---|---|
| update without expected value and without force (two siblings both accepted as fast forward) | 200, 200 |
| create only if absent (`expected = zeroId`) | 198, 200 |
| `Git.tag()` for the same new tag name, no force | 197, 198 |
| `Git.branchCreate()` for the same new branch name | 156, 199 |
| move the branch if unchanged, against delete it if unchanged | 200, 200 |

The files backend: 0 in every row. Reftable with the caller holding its own lock around read-compare-update: 0.

### Cause

Read in the sources and confirmed by a patch. `FileReftableDatabase.FileReftableRefUpdate.tryLock` only reads the current value ("lock" takes nothing). `RefUpdate.updateImpl` compares the expected value and the fast-forward condition against that read. `doUpdate` and `doDelete` then call `addReftable`, which takes the database lock and checks that the on-disk table list is current, not that the ref still has the value that was compared. Another thread of the same instance that wrote in between has already reloaded the stack, so the check passes and the later write replaces the earlier one. With separate instances the second writer's stack is out of date and it gets `LOCK_FAILURE`.

`ReftableBatchRefUpdate.execute` does check expected values under the lock: an atomic batch over two branches held (60 successes, history 60, shared; 326/326, per thread).

The class javadoc of `FileReftableDatabase` says "This class is threadsafe."

Candidate fix, tried: in `doUpdate` and `doDelete`, take the database lock, re-read the ref, return `LOCK_FAILURE` if it differs from `getOldObjectId()`, and only then call `addReftable`. With that patched class over the released jar (signature files removed), every reftable row of both tables above went to exactly one winner and nothing lost. The patched copy of the JGit source is not committed.

### Scope

- Reftable is opt-in (`extensions.refStorage = reftable`). Repositories on the default files backend are not affected.
- It needs two threads updating through **one** `Repository` instance with `RefUpdate`, or a porcelain command built on it.
- 6.10.1 has the same `tryLock` and `doUpdate`, without any database lock (read in its sources, not run).
- `master` on GitHub differed from 7.8.1 in this file only in ref storage conversion (diffed 2026-12-04). A search of the eclipse-jgit/jgit issues for "reftable" (7 open), of its Gerrit changes touching this file and open reftable changes, and one web search found nothing describing this. Not reported upstream at the time; reported on 2026-12-06 as [eclipse-jgit/jgit#332](https://github.com/eclipse-jgit/jgit/issues/332), see [the upstream reports list](../upstream-reports.md).

Workaround: use `BatchRefUpdate`, or one `Repository` instance per writing thread, or serialize ref writes in the caller.

## async-test-lib

`ReftableCasProbeTest` (4 threads, 50 rounds, one shared repository) shows the defect through the probe's own `@AfterAll` assertion: **198 updates reported successful, 50 commits in history**, one survivor per round.

No detector named it. Two reported:

- `AtomicityValidator` (PROMPT): compound accesses on `FileSnapshot` fields. Not the defect; whether they are real races was not checked.
- `InterruptMonitor` (FACT, HIGH): `FileUtils.delete:219` neither rethrows nor restores an `InterruptedException`. The catch in the source does ignore it (a retry sleep), but nothing in this probe interrupts a thread; the wording "caught" for a catch not shown to have run is #1757.

The gap is expected rather than a detector defect: read and write each run under JGit's lock, and what is missing is a recheck across the two. No new async-test-lib issue.

## Also seen, not chased

- Files backend and reftable alike, Windows: threads inserting the identical object at once sometimes got `ObjectWritingException: Unable to create new object` or "Access is denied" (all threads of the probe insert the same empty tree). Every such attempt was reported as a failure; nothing was lost.
- One run of the per-thread-instance case had one more commit in history than reported successes, with one exception: an update that threw had landed. Not reproduced on demand, cause not read.

## Not verified

- Linux and macOS; only Windows was run.
- JGit's receive-pack and HTTP server paths, and Gerrit. Which of them write refs through `RefUpdate` on a shared instance was not established.
- The DFS (`InMemoryRepository`) reftable backend.
- The candidate fix against JGit's own test suite; not run.

## Also this iteration

#1793, #1796, #1797, #1800 and #1805 were open at the start and green.
