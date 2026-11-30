# Ehcache 3.12.0: Cache.putIfAbsent under @AsyncTest

**Verdict:** probably a false positive, cause not yet verified. The detector reports a compound access on a `volatile`
field whose writers hold a monitor. The safe-publication exemption should cover that, and it did not. The probe's invariant held.

## How @AsyncTest was used

Probe: `async-findings/probes/ehcache/src/test/java/com/example/EhcachePutIfAbsentProbeTest.java`.

- Cache: `Cache<String, String>` on a heap pool of 1,000,000 entries, built in `@BeforeEach`.
- Body: key `"k" + seq / 6`, so six consecutive operations share a key. `prev = putIfAbsent(key, threadName)`.
  If `prev == null`, the body increments a per-key counter, and the counter must be 1.
- Annotation: `@AsyncTest(threads = 6, invocations = 300, detectAll = true)`.
- Agent: `includes=com.example;org.ehcache`.

## Output

```
[AsyncTest] AtomicityValidator trust=PROMPT (a prompt to verify; synchronization the library cannot see may make this correct)

ATOMICITY VIOLATIONS DETECTED:

Unsafe compound field accesses:
  - org.ehcache.impl.internal.concurrent.ConcurrentHashMap$Node.val: mixed read/write compound access across 4 threads

TOCTOU windows:
  - org.ehcache.impl.internal.concurrent.ConcurrentHashMap$Node.val: state changed between check/use windows on 4 threads

Fix: synchronize the full compound operation or use CAS-based primitives
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0
```

The test passed. The per-key winner counter never exceeded 1, so no key had two winners.

## Analysis

Read from the Ehcache 3.12.0 sources (`ehcache-3.12.0-sources.jar`, unpacked under
`async-findings/src-cache/ehcache/`):

- `ConcurrentHashMap.Node.val` is declared `volatile V val;` (line 649). The field is not missing its volatile.
- Every structural writer to `e.val` or `p.val` runs inside `synchronized (f)`, where `f` is the bin's head node
  (`compute` at line 1842, `merge` at line 2068, and the same pattern at lines 1060, 1151, 1229, 1752, 1952, 2506, 6468).
- Readers such as `get` read `e.val` without a lock. That is the design of this map, and it is the same design as
  the JDK's `ConcurrentHashMap` (Doug Lea's original), whose bin locks are monitors on the head node.
- The detector does observe bin-head monitors. `FieldAccessWeaver` hooks every `MONITORENTER` and
  `MONITOREXIT` in a woven method (`async-test-agent/.../FieldAccessWeaver.java`, lines 955 to 958), so the lock is
  recorded. An earlier draft of this report said otherwise; that was wrong and is corrected here.
- What the detector does with the recorded locks is the question. `AtomicityValidator.lockVerdict` (around line 1617)
  returns "safePublication" for a volatile field only when `isSafePublication` holds, that is, when every write of
  the round shared one lock (`everyWriteOfTheRoundSharedALock`, around line 1940). Ehcache's `Node.val` is volatile,
  so the exemption applies whenever the writes of one node share a lock.

So the reported "compound access" is a `compute` that holds its guard, and the lock-free `get` reads a
`volatile` value. No interleaving that gives a wrong result was found in the source.

## Fix

### 1. In the user's code

None. The probe passes, and Ehcache's `putIfAbsent` is correct for this use.

### 2. In async-test-lib: the cause is not yet known

The finding is a false positive only if the writes of one node really share a lock. The detector's exemption
needs that, and it failed on this run. The most likely reason, which is a hypothesis and not verified, is that a
node's writes do not share one lock. In Ehcache's `ConcurrentHashMap`, a write to node `e` holds the monitor of
the bin head `f`. When `e` is itself the head, that monitor is `e`. If `e` moves between head and non-head
(a removal or a bin split), the same node's writes hold two different monitors. The intersection is then empty, and
the round is reported. The run used only one trace, so this has not been shown.

Checking the hypothesis comes first, and it is cheap:

1. Log the monitor identities held at each write to one node in the probe, grouped by round.
2. If one node's writes show two different monitors, the hypothesis holds and the rule is working as written. The
   question becomes whether the writes are safe, which needs a rule that is precise about the two monitors.
3. If every write to that node holds the same monitor, the recorded lock set is wrong somewhere, and the fix is in
   the recording (`FieldAccessWeaver` or `AtomicityValidator.heldLocksOf`), not in the verdict.

Options, to choose between once step 1 has run:

- **Fix the recording (if step 3 holds).** Find which write's lock set is missing the bin-head monitor and why.
  This is the cleanest fix. `FieldAccessWeaver` is a Critical core element in the guardrails, so the change needs the
  full weaver test suite and an explicit review.
- **Accept two monitors that cover a node's writes (if step 2 holds).** A rule that treats a volatile field as
  safely published when every write holds a monitor, and each pair of writers shares at least one of their monitors,
  would cover this and still report a volatile field written under unrelated locks.
- **Do not** exempt any volatile field written under any lock. That would silence real races, such as two writers
  holding different locks, and would fail the buggy-subject side of the gate below.

### 3. Test gate (invariant 10 in CLAUDE.md)

A detector change ships both directions:

- Buggy subject: a volatile field written under two unrelated monitors, or with no lock, must still report.
- Correct twin: the Ehcache shape (a node written under its bin head, with lock-free volatile reads) must go silent.

The existing `AtomicityValidatorCoroutineTest` and `AtomicityOwnershipTakesTest` in
`async-test-lib/src/test/java/se/deversity/asynctest/diagnostics/` show the pattern for this detector. The new
tests should go there, in the same style, and run in the normal suite.

### 4. What would make this report right

- Step 1's trace, with the monitor identities per write.
- The test pair above, failing on the current code for the correct twin, and passing after the change.
- A rerun of the probe with the same invariant. The finding should disappear, and the invariant should still hold.

Until then the finding stays open. Nothing here has been changed in async-test-lib.
