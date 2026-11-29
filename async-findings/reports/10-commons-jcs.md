# Apache Commons JCS 3.2.1: `CacheAccess.putSafe` lets two callers win the same key

**Verdict:** confirmed defect (**[P2]**: violates `putSafe`'s primary insert-if-absent contract and silently overwrites values). `putSafe` promises to throw `ObjectExistsException` when the key already holds a value. It checks and then puts as two separate steps with no lock between them. Under contention, two callers both succeed on one key, and the second silently overwrites the first. The probe failed in 5 of 5 runs with the agent and 1 of 3 without it. A one-lock fix passed 5 of 5 runs. Not submitted upstream, and I did not check JCS's issue tracker for an existing report.

## How @AsyncTest was used

Probe: `async-findings/probes/jcs/`, class `JcsPutSafeProbeTest`.

- Region per test via `JCS.setConfigProperties`: LRU memory cache, `MaxObjects=10000`, `IsEternal=true`. That rules out eviction and expiry for the 512 keys used.
- Body: `cache.putSafe(k, v)` on a random key in 0..511. A call that returns normally counts as a win for its key. `ObjectExistsException` is the expected loss.
- `@AfterEach`: no key may have more than one win, since nothing removes or evicts.
- `@AsyncTest(threads = 6, invocations = 300, detectAll = true)`, agent `fields=true;collections=true;includes=com.example;org.apache.commons.jcs3`, `-Dlicense.mock.mode=true -Dasync-test.report.full=true`.

## Output

The invariant failed. These are the five agent runs:

```
JcsPutSafeProbeTest.tearDown:44 keys whose putSafe succeeded more than once (key=successes) ==> expected: <{}> but was: <{2=2, 338=2, 428=2}>
... but was: <{241=2, 276=2, 399=2}>
... but was: <{60=2, 157=2, 259=2, 289=2, 491=2}>
... but was: <{397=2}>
... but was: <{397=2}>
```

Without the agent (`probes/jcs-noagent/`, the same test with no `-javaagent`), 1 of 3 runs failed: `but was: <{47=2}>`. So the race is real, not something the agent introduces. The agent's extra scheduling makes it far more frequent.

The detector reported only:

```
[AsyncTest] AtomicityValidator trust=PROMPT
Unordered writes:
  - org.apache.commons.jcs3.engine.ElementAttributes.lastAccessTime: written by 2 threads with no lock and no order between the stores
```

That is a last-access timestamp, where last writer wins, and it is not the defect. **The detector did not name `putSafe`. The defect was found by the invariant in `@AfterEach`, under the contention `@AsyncTest` generates.** The check-then-act runs through method calls on a cache, not a field read and write, so the field-level detectors have nothing to match. This is worth a look in async-test-lib: `NonAtomicConcurrentMapUpdateDetector` catches the same shape on a `ConcurrentMap`, but JCS's memory cache sits behind its own API.

## Analysis

From `commons-jcs3-core-3.2.1-sources.jar`, `org/apache/commons/jcs3/access/CacheAccess.java` lines 199-218:

```java
/** ... If there is currently an object associated with name in the region an
 *  ObjectExistsException is thrown. ... */
public void putSafe( final K key, final V value )
{
    if ( this.getCacheControl().get( key ) != null )
    {
        throw new ObjectExistsException( ... );
    }
    put( key, value );
}
```

Two threads can both read `null` and both `put`. The javadoc makes `putSafe` the "insert only if absent" operation. A caller using it to elect one owner of a key, or to avoid clobbering a value, gets two owners, and the first value is lost without any exception.

## Fix

**Candidate, verified with the agent:** do the check and the put under one monitor shared by every `CacheAccess` of the region, the region's `CompositeCache`:

```java
public void putSafe( final K key, final V value )
{
    synchronized ( this.getCacheControl() )
    {
        if ( this.getCacheControl().get( key ) != null )
        {
            throw new ObjectExistsException( ... );
        }
        put( key, value );
    }
}
```

- Verified: a shadowing copy of `CacheAccess` in `probes/jcs-fix/src/test/java` passed 5 of 5 agent runs. The original failed 5 of 5. `javap` shows a `monitorenter` in the compiled `putSafe`, and the surefire classpath lists `target/test-classes` before the JCS jar, so the patched class was the one loaded.
- Not verified: the fixed class without the agent. Not measured: what the region-wide lock costs `putSafe` throughput.
- Limit: this orders `putSafe` against `putSafe` only. A plain `put` may still overwrite, which its contract allows.
- A better upstream fix is an atomic putIfAbsent down through `CompositeCache` and the memory caches, since `AbstractMemoryCache` already keeps a `ConcurrentMap`. That is a bigger change and was not tried.

**In async-test-lib:** consider whether a check-then-act through a non-`Map` API is in scope for any detector. Today only the test's own invariant catches it.
