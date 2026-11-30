# greenrobot EventBus 3.3.1, ExpiringMap 0.5.11, Shiro 3.0.2: no defect; pooled hand-off reported as concurrent writes

**Verdict:** no library defect. All three libraries held every invariant. EventBus's signals come from objects it pools and hands between threads under `synchronized (FIND_STATE_POOL)`. AtomicityValidator and SharedCollectionDetector treat each pooled object's fields and lists as written concurrently by several threads, although every hand-off passes through the pool's monitor. **A minimal control reproduces this (E24).** It is a sixth async-test-lib false-positive class, and it explains two earlier signals I had left unverified: Velocity's parser pool ([index](00-index.md), iteration 10) and DBCP2's `DelegatingConnection` fields (iteration 11).

## How @AsyncTest was used

All three probes: `@AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)`, agent `fields=true;collections=true;includes=com.example;<library package>`, async-test-lib from main `146fb6060`.

- **EventBus** (`probes/eventbus/GreenrobotEventBusProbeTest`): one subscriber registered for the whole run. Body: `post(new Msg(id))`, register a new transient subscriber, `postSticky`, unregister it. `@AfterEach`: the permanent subscriber received every posted id exactly once, nothing threw, and after a final `postSticky(-1)` `getStickyEvent` returns -1. Passed.
- **ExpiringMap** (`probes/expiringmap/ExpiringMapProbeTest`): a `maxSize(16)` map, an unbounded map and a 1 ms `CREATED`-expiry map with an expiration listener. `@AfterEach`: the bounded map holds at most 16, putIfAbsent winners = size, and every entry's listener fired exactly once. Passed, with no detector output.
- **Shiro** (`probes/shiro/ShiroMemorySessionDaoProbeTest`): `MemorySessionDAO` create, `readSession`, and delete for half of them. `@AfterEach`: ids unique, every created session reads back as the same object, and active sessions = created - deleted. Passed, with no detector output.

## Output (EventBus)

```
[AsyncTest] AtomicityValidator trust=PROMPT
  - org.greenrobot.eventbus.SubscriberMethodFinder$FindState.subscriberInfo: mixed read/write compound access across 3 threads
  - org.greenrobot.eventbus.SubscriberMethodFinder$FindState.clazz: mixed read/write compound access across 3 threads
Unordered writes:
  - org.greenrobot.eventbus.SubscriberMethodFinder$FindState.subscriberClass: written by 3 threads with no lock and no order between the stores
[AsyncTest] SharedCollectionDetector trust=PROMPT
  Concurrent Write Violations (data corruption risk):
    - java.util.ArrayList (ArrayList): write operations from 3 threads (writes: 6) - DATA CORRUPTION RISK
    - java.util.HashMap (HashMap): write operations from 3 threads (writes: 3) - DATA CORRUPTION RISK
[AsyncTest] NonAtomicConcurrentMapUpdateDetector trust=VERDICT
  (on METHOD_CACHE: get, find, put of a class's subscriber methods; memoization, as in JEXL, Joda-Time, XStream, fastjson2)
```

## Analysis

`SubscriberMethodFinder` (3.3.1 sources, lines 95-120) keeps a small array `FIND_STATE_POOL` of scratch `FindState` objects:

```java
private FindState prepareFindState() {
    synchronized (FIND_STATE_POOL) {
        ... take a FindState out of the array, null the slot ...
    }
    return new FindState();
}
private List<SubscriberMethod> getMethodsAndRelease(FindState findState) {
    List<SubscriberMethod> subscriberMethods = new ArrayList<>(findState.subscriberMethods);
    findState.recycle();
    synchronized (FIND_STATE_POOL) { ... put it back in a free slot ... }
    return subscriberMethods;
}
```

One thread at a time owns a `FindState`. It fills `clazz`, `subscriberClass`, `subscriberInfo` and the object's `ArrayList`/`HashMap` fields, clears them in `recycle()`, and returns the object under the pool lock. The next owner takes it under the same lock. Every write by one owner happens-before every access by the next. The code is correct.

Control `E24PooledHandOffTest` (in `probes/controls/`) copies the shape: a `Scratch[4]` pool taken and returned under `synchronized (pool)`, and a `Scratch` whose `clazz` field and `ArrayList` are used outside the lock by its one owner.

```
[AsyncTest] AtomicityValidator trust=PROMPT
  - com.example.E24PooledHandOffTest$Scratch.clazz: mixed read/write compound access across 6 threads
[AsyncTest] SharedCollectionDetector trust=PROMPT
    - java.util.ArrayList (ArrayList): write operations from 5 threads (writes: 264) - DATA CORRUPTION RISK
```

So the detectors count *threads that ever touched* an object rather than threads that touched it *without a happens-before edge from the previous owner*. A monitor on an unrelated object, the pool, which is the textbook way to hand off ownership, does not count. Object pools are common in libraries: EventBus's `FindState`, Velocity's parser pool (`SimplePool`, `synchronized` `get`/`put`), every JDBC pool's connection wrappers. The library already has a happens-before model (the CLAUDE.md invariants and `HappensBefore.release/acquire`). The detector messages tell users to declare such hand-offs with `HappensBefore.release(...)` and `acquire(...)`, but a user cannot do that inside third-party library code.

**Proposed fix (not implemented):** have AtomicityValidator and SharedCollectionDetector order accesses by the monitor edges the agent already records (MONITOREXIT by the giver, then MONITORENTER of the same monitor by the taker), so that a sequence of owners linked by one monitor is not "concurrent". Pin it with E24 (silent), and keep a twin where one thread uses the object *after* returning it to the pool (must fire).

## Fix

- **EventBus, ExpiringMap, Shiro:** nothing needed.
- **async-test-lib:** the hand-off ordering above.
